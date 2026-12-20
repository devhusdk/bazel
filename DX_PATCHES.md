Patched Bazel 9.4.0 for rules_dx. Bazelisk: put `devhusdk/<tag>` in `.bazelversion`.

The build label of release `9.4.0-dxN` is `9.4.0-dxN`. Bazel's `bazel_compatibility` check treats
it as release 9.4.0. (9.4.0-dx1 shipped with the bare label `9.4.0`.)

Base: the upstream release 9.4.0 (tag `9.4.0`).

On top:

- Remote repo contents cache: reproduce symlink loops when prefetching into external repos, keep
  files in place while prefetching, only cache repos whose symlinks can be reproduced, don't cache
  repos whose root is a symlink (bazelbuild/bazel#31442, #31444, #31446, #31452).
- A repo that the remote repo contents cache injected into memory is reused by later commands
  on the same server without asking the remote cache again, while its recorded inputs are up to
  date, `--remote_cache_ttl` hasn't passed and the cache options are unchanged. Commands after
  `--nokeep_state_after_build` no longer wait for several round trips per repo. In-memory repos
  are dropped when the remote cache, instance name, remote executor or disk cache changes.
- With the local repo contents cache enabled, a remote repo contents cache hit still stays in
  memory and only the files read are downloaded, since analysis fetches the repos of every
  toolchain it considers and every target it configures, including those whose actions never run.
  A local action downloads only the files it reads, and the repo stays in memory. If a command
  materializes such a repo in full, e.g. for a repo rule that uses its files by path, the end of
  the same command hard links it into the local repo contents cache, so other output bases share it
  instead of downloading it again. The repo stays where it is under `external/`, with a marker file
  of its own. A repo held in memory shows up, as upstream, as an `external/<repo>` directory that
  holds only its prefetched `.bzl`, `REPO.bazel` and `.bazelignore` files and the files local
  actions read, and without a marker file there. An interrupted command leaves its hits for the
  next command of the server to share.
- With the disk cache, a file of an external repo held in memory that is downloaded, e.g. because a
  local action reads it, is a hard link to its disk cache entry instead of a copy, so its contents
  are stored once and other output bases and later servers get it without a copy or a download.
  The entry takes the read-only permissions of the file, so a write to the file can't change it; a
  writable entry is verified while it is copied and replaced by a link to the read-only copy, and
  an entry linked with the other executable bit, an entry of another user, a disk cache on another
  file system or Windows get a copy as before. A repo that is materialized in full, e.g. for a repo
  rule or `bazel vendor`, replaces its links by copies, as it is read natively and may be edited.
  An entry of another user that can't be refreshed is still a hit. The garbage collection of the
  disk cache counts a linked entry but deletes it only after all others and only to bound the
  size. A linked file whose ctime changed because another output base linked the entry isn't
  hashed again. Upstream: not filed yet.
- A remote repo contents cache hit is also stored in the local repo contents cache as
  `<hash>/<key>.remote_hit`: its marker file, Tree, the files injecting it prefetches and the end
  of its `--remote_cache_ttl`. The end of each command adds the files that Bazel read from the
  repos it keeps in memory, such as BUILD files, which it no longer downloads again either. Until
  the end of the TTL, other servers and output bases with the same remote cache options inject the
  repo from it with no remote call, as a server already does with the repos it keeps in memory.
  A file lost from the remote cache meanwhile is handled as for those repos. Garbage collection
  deletes stored hits older than `--repo_contents_cache_gc_max_age`.
- Package loading downloads the BUILD file of a repo held in memory without holding a Skyframe
  thread: `PackageFunction` asks the file system to fetch it through
  `FileSystem.prefetchFileAsync` and restarts once the contents are in memory. Before, each
  package's first read blocked a loading thread for a round trip, so analysis loaded at most
  `--loading_phase_threads` packages per round trip. The BUILD file still isn't written to disk,
  and a failed download is reported by the read as before. Upstream: not filed yet.
- Every remote call of the remote repo contents cache fails after `--remote_timeout`, even if it
  is stuck outside a gRPC call. The repo is then fetched and the remote repo contents cache is
  skipped for the rest of the command, with a single warning.
- Treat remote repo contents cache hits with lost files as misses, fixes "Missing digest"
  (#30218, #33001).
- Create the parent directory of a prefetched output symlink (#32451, #33003, #33004).
- Avoid false-positive normalization in `OsPathPolicy.needsToNormalize` (#32601, #32931).
- Garbage collection for the repository cache (#33000); lookups and stores no longer recreate or
  age entries. It skips only the entries in use, which reads and stores lock through
  `<hash>.lock`, instead of the whole pass while any server runs a command (#33322, #33323). A
  dx14 or older server doesn't take the entry locks, so a lookup of it can race this GC. The end
  of a command also collects, at most once every ten minutes and on a background thread that
  shutdown waits for, since a server that is never idle or is shut down after a command never ran
  the idle task and let the cache grow without limit. That part is not filed upstream yet.
- Garbage collection of the repo contents cache deletes entries no live server uses, instead of
  taking a global lock that every server holds while it runs (#33172), and
  `--repo_contents_cache_gc_max_size` bounds the cache size, deleting the least recently used
  entries first (#33173). Entries of the old layout are collected as well, and count toward the
  size limit, which servers that are never idle also enforce at the end of a command, at most
  once every ten minutes, on a background thread that shutdown waits for.
- A repo contents cache hit in a command that doesn't analyze, such as `query`, no longer marks
  the entry as recently used for `--repo_contents_cache_gc_max_age` and
  `--repo_contents_cache_gc_max_size`, since queries load the repos of every `select()` branch.
  The entry is marked once a command of the same server analyzes a target that depends on the repo.
  An entry that a query created and no analysis ever used is collected after one day instead of
  `--repo_contents_cache_gc_max_age`, unless that is 0: before, one query over `deps(//...)` kept
  the toolchains of every host for two weeks. Not filed upstream yet.
- A server holds the locks on the repo contents cache entries it links only while a command runs.
  Between commands it releases all of them, so that `--repo_contents_cache_gc_max_size` holds
  while many servers stay alive: before, a server kept every entry it ever linked until it
  exited, and a few busy servers locked more than the limit. A command that analyzes first marks
  the entries that the server's analysis used as recently used, so the size limit deletes those
  of busy servers last. The next command locks them again, and fetches those deleted meanwhile.
  Not filed upstream yet.
- `--repo_contents_cache_gc_max_size` keeps the entries used in the last
  `--repo_contents_cache_gc_keep_recent` (default off), so that workspaces whose repos don't fit
  in the limit together stop deleting and fetching the same repos over and over. Instead,
  `--repo_contents_cache_gc_min_free_space` deletes the least recently used entries, recent ones
  included, while the disk has less free space than that. It is checked at the end of every
  command, and collects at most once a minute while the disk stays low. Collected entries leave
  the trash right away, and the server log records how many were deleted. Not filed upstream yet.
- Repo contents cache GC makes a read-only contents directory writable before moving it to the
  trash, instead of failing and leaving it behind, and collects contents directories without a
  recorded inputs file once they are an hour old and their entry lock is free. One it can't move
  is logged as a warning and left behind, without stopping the rest of the GC.
- `--experimental_repo_contents_cache_read_only` (default off): the directories and files of a
  repo moved into the repo contents cache are made read-only, so writes through
  `external/<repo>` fail instead of changing the entry for every workspace. Copies of their files
  are read-only too, so actions that copy an external source file and then modify the copy fail.
  Files with more than one hard link stay writable. If marking fails, the entry stays writable
  and a warning is printed. `bazel vendor` makes its copies writable. No effect on Windows. The
  flag isn't part of the entry hash, so an entry marked read-only is served read-only to every
  workspace sharing the cache, including those without the flag, and a Bazel without the GC fix
  above, such as dx11, aborts its GC at each such entry.
- With `--experimental_repo_contents_cache_read_only`, the idle GC makes entries with identical
  contents share one copy: it moves one entry's contents to `_shared/<digest>` next to `v2`, drops
  the other copies, and makes each entry's contents directory a symlink to it. An edit to a .bzl
  file that a repo rule loads changes the predeclared inputs hash of its repos without changing what
  they contain, so each such edit used to add a full copy. Fetches don't hash anything: GC looks for
  entries to share at most once per 10 minutes across servers, and hashes only entries whose file
  count and size match another entry or a shared copy, with BLAKE3. It stores each digest in
  `<id>.contents_digest`, keyed by the file count and newest ctime of the contents, and reads the
  files again only once they change. The digest covers names, types, sizes, file contents, symlink
  targets and the modes of files and directories. An entry keeps its own contents if it contains
  anything else, such as a named pipe, a hard-linked file, or a path anyone can write, if a server
  uses it, or if an I/O error stops the move or the link, which GC logs as a warning. GC checks for
  an interrupt at every file, entry and deletion, and leaves the dropped copies in the trash, so the
  next command waits only for the step in progress. If linking fails after the move, GC moves the
  contents back only if no other entry links them yet; otherwise the entry is left without contents,
  is a miss, and is fetched again. An entry whose contents a crash left moved but not linked is a
  miss too, and GC deletes it. GC deletes shared contents with the last entry that links them, and
  the size limit counts them once. A Bazel without this change reads shared entries, deletes their
  links, and counts only the links toward the size limit. Not filed upstream yet.
- Windows: skip the WSL `bash.exe` when `BAZEL_SH` is unset (#32508, #32509).
- Windows `sh_binary` launcher: the bash it runs comes before any other `bash.exe` in `PATH`, so
  `#!/usr/bin/env bash` starts the same one. A bash of another MSYS2 or Git installation lost the
  environment, such as `RUNFILES_MANIFEST_FILE`. Not filed upstream yet.
- Keep CRLF line endings when patching (#32510, #32511).
- Windows Java launcher sets `JACOCO_MAIN_CLASS` (#32479, #32480).
- `proguard_allowlister` in C++, accepts leading whitespace (#32999).
- `@bazel_tools//tools/jdk:proguard_allowlister` uses the prebuilt binaries of java_tools v23.0
  where they exist, so Java-only builds don't need a C++ toolchain for the execution platform
  (#32316, #32318). Remove once the bundled rules_java selects the prebuilt itself.
- Recreate directories of empty tree artifacts on action cache hits (#32474).
- `--rules_dx_requires_patched_bazel`: a no-op common option. rules_dx's rc files set it, so a
  Bazel without these patches fails fast with an unknown-option error.
- Repo rules and module extensions retry deleting their working directory (Windows locks)
  (#33091, #33092, merged on master, where only Windows retries).
- Windows: fix params file quoting for MSVC (#31570); don't hang on compilation actions.
- Run without the repo contents cache if its lock can't be acquired (#33097; master instead
  reports a clear error, #33098); stop using the remote repo contents cache once the remote cache
  is unreachable (#32930, #33089); treat local repo contents cache entries without contents as
  misses (#33101, #33102, merged on master).
- Don't crash when rewinding is asked to recover a lost repo file: fail with
  `LOST_INPUT_IS_SOURCE` (code 2, given its name back as upstream does) before checking whether
  rewinding is enabled, and fetch the repo again; other lost source files still crash (#33099).
- Propagate analysis failures of toolchains with `--allow_analysis_failures` (#32421, #33095).
- Use the actual target's key when an aspect follows an alias (#33171).
- Remote downloader: check the blob digest before reading it (#33187), and use its own circuit
  breaker (#33105, #33106, merged on master).
- Retry replacing `server_info.rawproto` when access is denied (#33444, #33445).
- A client whose connection a live server refuses (the server stopped listening and is shutting
  down, e.g. after `--max_idle_secs`) waits the post-shutdown grace period for it to exit before
  killing it, instead of killing it at once as "non-responsive" (`server_unresponsive`). Not
  filed upstream yet.
- An idle server no longer shuts down right after answering a client's ping, which made the
  client's next command fail with "Server terminated abruptly" (exit 37): the ping wakes the idle
  watcher, which saw the deadline passed. A command or ping that started during the wait now
  restarts the idle period, and the watcher stops accepting commands atomically before it shuts
  down, so a later ping or command is refused with `UNAVAILABLE` and the client starts a new
  server. Not filed upstream yet.
- Skip gcov in `collect_cc_coverage.sh` when there are no `.gcda` files (#33100).
- Don't request discovered scheduling dependencies individually (#32456, #32470).
- Don't reopen a `LazyFileOutputStream` after close (leaked handles of stale downloads) (#33103,
  #33104, merged on master).
- Windows worker sandbox: keep unchanged input and worker-file copies (checked by digest)
  instead of deleting and copying them again for every request.
- Bazel's own writes to `MODULE.bazel.lock` and the hidden lockfile no longer mark module
  extensions and their dependents dirty on the next command (#33135). With
  `--lockfile_mode=refresh`, registries are still refetched when such a write changes the
  registry file hashes or selected yanked versions.
- Toolchain resolution only analyzes the registered toolchains of the requested toolchain type,
  skipping native `toolchain` declarations of other types (bazelbuild/bazel#31046). Drop once a
  Bazel release carries it.
- `toolchain_type` targets are analyzed without a configuration, like `constraint_value`, so each
  toolchain type is analyzed once instead of once per configuration that requests it (#32216,
  merged on master). cquery shows them in the null configuration. Drop once a Bazel release
  carries it.
- Registering a platform and an alias to it, or two aliases to the same platform, as execution
  platforms no longer crashes with "Multiple entries with same key". The first registration keeps
  its place (62b93b56d1, merged on master). Drop once a Bazel release carries it.
- Propagate analysis phase flags such as `--check_visibility` to the no-config configuration
  (#31309; its Skycache codec commit has no counterpart in 9.4.0) and expand the registered
  toolchains once per `--extra_toolchains` instead of once per configuration (#31592).
- `--experimental_analyze_toolchain_declarations_once` (default off): the `target_settings` of a
  `toolchain` are evaluated in the target configuration during toolchain resolution instead of
  being its dependencies, and native `toolchain` targets that don't depend on the configuration
  are analyzed once without a configuration instead of once per configuration (#31301), also when
  their `toolchain_type` or constraints are native `alias` targets without a `select()`. With the
  flag off, `target_settings` are dependencies analyzed in the toolchain's configuration, as in
  9.4.0-dx7 (9.4.0-dx8 evaluated them in the target configuration regardless of the flag).
- `--experimental_static_exec_baseline` (default off): exec configurations' `-exec-ST-<hash>` is
  computed against the exec transition applied to default options instead of to the top-level
  options, so the same exec configuration gets the same output directory whatever the command
  line, e.g. with or without `--host_copt` when the tool's transition resets it
  (bazelbuild/bazel#28989). `--experimental_exec_config` is now non-configurable.
- `cc_common.get_memory_inefficient_command_line`, `get_environment_variables` and
  `get_tool_for_action` apply the path mapper when called from a `map_each` callback, and
  `get_memory_inefficient_command_line` takes an optional `expander` (#30789).
- Starlark transitions may set `--experimental_generate_llvm_lcov`,
  `--experimental_use_llvm_covmap` and `--experimental_strict_java_deps`, so rules can build
  runtime libraries without LLVM coverage instrumentation or Java strict deps settings.
- The exec transition resets `--allow_analysis_failures` instead of copying it, so tools of
  `expect_failure` analysis tests share the regular exec configuration.
- The exec transition resets `--experimental_generate_llvm_lcov` instead of copying it, so tools
  of targets that set it share the regular exec configuration.
- `--experimental_exclude_xcode_from_exec_config` (default off): the exec transition resets
  `--xcode_version` and `--xcode_version_config` to their defaults instead of copying them, so
  tools use the executor default Xcode and targets whose transitions only pick another Xcode or
  `xcode_config` share their tools' exec configuration. An execution platform that needs a
  specific Xcode sets it with `platform(flags = ...)`. Not filed upstream yet.
- A `select()` branch set to `None` takes the attribute's default without being checked against
  its `values`, like an unset attribute; concatenations are still checked (#33303, #33304).
- A `config_setting` used as a `select()` key on an attribute of a symbolic macro gets visibility
  delegation like a label passed as an attribute value: it is checked against the caller, not
  only the macro's package. Keys that pass the old check against the consumer are still
  accepted. Not filed upstream yet.
- `--announce_rc` redacts the values of credential flags such as `--remote_header` (#33372, #33373).
- Merkle trees for remote cache lookups: cache checks no longer wait on input uploads (#32772),
  source artifact metadata is looked up once per input (#32679), and the subtrees of external
  repos are reused across spawns (#33353). Subtrees of tree artifacts (#33409) and tracked source
  directories are also found by content, so unchanged ones are reused when their metadata is
  recreated. Untracked source directories (`BAZEL_TRACK_SOURCE_DIRECTORIES=0`), whose metadata is
  only an mtime, are not, so an edit that keeps the mtime gets a new subtree; source directories
  with equal metadata no longer share a computation (#33408). Source directory files are
  digested in parallel, and Merkle tree threads run at high priority (honored on Windows), so
  local actions can't starve them.
- Cache checks don't queue behind source directories. Building a remote action no longer takes one
  of a CPU-count of semaphore permits for its whole duration, which included waiting for the file
  system. Memory stays bounded: a Merkle tree pool thread (one per CPU) holds a spawn's sorted
  inputs and builds its uncached tree artifacts and runfiles trees inline. While a subtree waits
  for a source directory, the spawn drops its sorted inputs and sorts them again once its subtrees
  are known; it only keeps them while a subtree is built by another thread or uploaded. Source
  directories are listed and digested on the digest pool, at most one per pool thread at once, so
  a Merkle tree thread never waits for the file system and a spawn whose tree is cached doesn't
  wait for spawns that read large external source directories. When a file of a directory fails to
  digest, its other batches stop, and the directory gives up its turn once all have.
  `--experimental_throttle_remote_action_building` now only limits concurrent input uploads. Not
  filed upstream yet.
- `--shell_executable_target=<label>`: the label's executable is the shell of genrules,
  `run_shell`, `resolve_command` and extra actions, with its files and default runfiles as
  inputs, so the shell path in the key is an exec path and the shell is part of the key
  (#33402). Test actions and `bazel run` keep `--shell_executable`. Rules without toolchain
  resolution, such as build settings, don't depend on it, so an execution platform with
  `required_settings` on a Starlark flag stays valid. A shell that is incompatible with the
  rule's execution platform does not make the rule incompatible; the rule keeps
  `--shell_executable`.
- `--experimental_output_paths=strip` works on Windows. Path mapped spawns, which the local
  strategy can't run in the main execroot, fall through to a new `hardlink-sandbox` strategy
  (default strategies on Windows: `worker,local,hardlink-sandbox`) that runs them in an execroot
  of hard links to their inputs, copying where hard links fail. It doesn't isolate spawns, so it
  is never registered as `sandboxed`, and it only accepts path mapped spawns, even when a
  `--strategy` flag names it. `windows-sandbox` rejects path mapped spawns, since it runs in the
  main execroot. External repo Merkle subtrees are also reused for path mapped spawns whose mapper
  leaves the repo paths unchanged. A path mapped spawn deduplicated against one in another
  configuration replaces its tree artifact directory instead of failing to rename onto it.
  Upstream: #33405, #33406, #33411, #33412.
- `hardlink-sandbox` keeps the execroots of finished spawns during a command and only links what
  differs for the next spawn with the same mnemonic, unless `--noreuse_sandbox_directories` is
  set. On Windows, linking a few thousand inputs took longer than many of the Rustc actions that
  used them. An input is kept if its digest is the same. A directory that the previous spawn
  changed, which its change time tells, is emptied first. Not filed upstream yet.
- When `hardlink-sandbox` can't link an input with a known digest, it links to a copy of it below
  its sandbox directory, which later spawns share, instead of giving every spawn its own copy.
  NTFS allows 1024 links per file, and every stashed tree and every tree that waits for the
  asynchronous tree deleter holds one, so the Rust toolchain files that all Rust spawns share
  (`process_wrapper.exe`, the stdlib) hit the limit in a large build. From then on each spawn
  copied about 470 MB of inputs, which filled the 220 GB disk of the Windows arm64 runner
  ("Could not copy inputs into sandbox: ... There is not enough space on the disk").
  A copy is made once per 1023 links, and only shared by inputs of the same source and digest.
  Spawns that need the same copy wait for it interruptibly; a failed copy is deleted; once a
  fresh copy can't be linked either, the file system has no hard links and spawns copy on their
  own without waiting. Not filed upstream yet.
- On Windows, worker sandboxes stage existing regular input files as hard links, or as copies
  that keep their modification time, instead of file symlinks. Path mapped Javac workers staged
  through symlinks failed to start their JVM ("Unable to load ...\lib\modules") while the same
  JDK ran from the hard links of `hardlink-sandbox`. Not filed upstream yet.
- Worker sandboxes that can't hard link an input with a known digest link to a copy of it that
  all workers share for the command, below `_link_sources` in the worker directory, like
  `hardlink-sandbox` does, instead of each worker keeping its own copy. Every worker directory
  holds a link to each of its inputs for as long as the worker lives, so the Rust toolchain files
  that the quality workers share hit the NTFS limit of 1024 links, and each further worker copied
  them: the Windows arm64 runner's 220 GB disk filled ("FileSystemException: rustc_driver-*.dll
  -> ...\bazel-workers\worker-58-DxQualityParse_0\...: There is not enough space on the disk").
  The next build deletes the copies of earlier commands that no running worker has open. Not filed
  upstream yet.
- Worker sandboxes that stage inputs as copies or hard links (Windows) leave a file that no input
  of the request needs in place while the worker holds it open, and delete the rest of its
  directory. The next request's cleanup tries again; with in-memory tracking it traverses the
  sandbox to do so. Before, a Scalac worker holding a classpath jar of an earlier request open
  failed the next request with "IOException while preparing the execution environment of a
  worker: ... header_error_prone_annotations-2.50.0.jar (Permission denied)", since Windows can't
  delete or rename an open file, nor rename a directory that contains one. An open input whose
  content changed still fails. `WindowsFileSystem.delete` throws `FileAccessException` for
  access denied, like the other file systems. Not filed upstream yet.
- Spawns with the `low-local-priority` execution requirement wait for local resources behind
  every other local spawn; a slot that no regular request fits still goes to them. rules_dx sets
  it on lint mnemonics with `--modify_execution_info`, so critical path compiles don't queue
  behind leaf lint actions. Not filed upstream yet.
- A `low-local-priority` spawn fetches its remote inputs only once it holds its local resources,
  in the local and sandboxed runners. Before, every queued lint spawn fetched its inputs while it
  waited, so hundreds of fetches took server CPU and memory from the critical path spawns ahead of
  them. Not filed upstream yet.
- Loading-phase traversal (`query` preloading) no longer crashes with "returned non-null value
  but requested dependencies that weren't computed yet" under `--keep_going` when a dep failed
  with an error other than a missing package or target, such as a refused repository fetch. The
  target takes the dep's error instead. Not filed upstream yet.
- The oldest waiting local spawn reserves the local resources it asks for: a later spawn that
  could delay it waits behind it, while other spawns still start. A spawn can't delay it if what
  it takes leaves enough of every resource the oldest one asks for, or if the oldest one has to
  wait for a larger running spawn anyway, and that one releases enough for both. Before, single
  CPU spawns kept taking each CPU freed while a `resources:cpu:2` test waited for two free at
  once, so it only started once nothing else was queued. Not filed upstream: the open draft
  #33360 covers the same starvation (#33358).
- `query --keep_going` no longer crashes with "Unexpected Exception type from PackageValue" when
  a package loads from, or depends on, the repo of a module extension that failed. Under
  `--keep_going` the package takes the extension's error, which is not a missing package error;
  the query now reports it as one. Not filed upstream yet.
- A remote output that an action rewrites after its spawn, like the path mapped Javac `.jdeps`,
  takes the metadata of its local contents. Before, the stale remote entry was kept, and a later
  prefetch downloaded the cached contents over the local file ("Permission denied" on Windows).
  Not filed upstream yet.
- Path mapped spawns with the same action key run once per build even without `--disk_cache` or
  `--remote_cache`. `RemoteSpawnCache` returned before it registered the spawn when no cache
  could be read or written, so every configuration of a path mapped action ran again. Not filed
  upstream yet.
- Deleting the directory of an in-memory remote repo waits for its materializations that
  outlive their interrupted callers, and cancelling a download waits for its move into the repo.
  Before, a refetch could fail with "Directory not empty" or be undone by late downloads. Not
  filed upstream yet.
- `--experimental_repository_disable_download_cache_hits` (default off): with
  `--repository_disable_download`, downloads also fail for files in the repository cache or a
  `--distdir`. Before, `query 'deps(...)'` with downloads disabled still extracted each archive in
  the repository cache, including toolchains of other hosts, into the repo contents cache. A
  refused download fails the fetch even with `allow_fail = True`, as the fallback of a
  reproducible repo rule would be cached and used by later commands that allow downloads. Not
  filed upstream.
- A remote repo contents cache hit kept in memory writes a copy of its marker file to
  `<output_base>/remote_repo_markers/<repo>`, removed once the repo is materialized or evicted,
  so tools can read the inputs of a repo that has no marker in `external/`. Not filed upstream.
- Install base garbage collection also deletes `<md5>.tmp.*` directories older than
  `--experimental_install_base_gc_max_age`, left behind by a client killed while extracting, once
  no client holds the install base lock. Before, they were never deleted. Not filed upstream yet.
- `PlatformValue.Key` caches its hash code and hashes only the size of its `--flag_alias` map, so
  a platform lookup no longer walks every alias of the build (upstream c81d8eb and 05ff55a on
  master, adapted to the no-config options key field of #31309). Drop once a Bazel release
  carries it. Configurations with the same `--flag_alias` values also share one interned alias
  map, so comparing these keys is an identity check instead of a walk over every alias
  (upstream 5d8de65 on master).
- A symlink output whose target is a trusted remote output that was never downloaded, such as a
  `ctx.actions.symlink` under `--remote_download_toplevel` or `minimal`, keeps its action clean
  while the raw symlink target still equals the recorded resolved path, the target is still
  absent and its nearest existing parent is a canonical directory. Re-pointing the symlink, even
  at another missing path, expired metadata or a deleted materialized top-level output still
  invalidates the action. Before, the dangling symlink failed to resolve and the action was
  reported as modified on every command. Backport of bazelbuild/bazel#31730. Drop once a Bazel
  release carries it.
- `@local_config_xcode` runs the default `xcodebuild -version` query and every installed Xcode's
  `xcodebuild -version -sdk` query at the same time from one script, calls each Xcode's
  `usr/bin/xcodebuild` without an `xcrun` lookup, and on macOS runs the `xcode-locator` that Bazel
  ships in `@bazel_tools` (`tools/osx/xcode-locator-prebuilt`) instead of compiling one. It
  compiles as before when that file is missing. The generated BUILD file is unchanged. Upstream
  moved the rule to apple_support; the concurrent queries are bazelbuild/apple_support#722.
- The source and output file checks of an incremental build run on one pool of reused threads,
  and each worker takes the keys in chunks and decides itself which to check. Before, every
  command started a few hundred threads for these checks and fed the source scan one key at a
  time from the main thread. A worker that is interrupted makes the check throw instead of
  returning a partial diff, and an exception in a check reaches the command instead of only the
  thread's uncaught exception handler. Upstream: #33554.
- Action conflict checking remembers up to 16 top-level target sets found free of conflicts,
  until a configured target or aspect is evaluated, a dirtied one is left unevaluated, one is
  deleted from the graph, a build fails or the analysis cache is dropped. Alternating `bazel build //a` and `bazel build //b`
  without changes no longer checks every build. Before, only the latest checked set was
  remembered. Upstream: #33555.
- After a build that found an action conflict, the next build that checks and finds none forgets
  the earlier conflict, so later unchanged builds skip the check again. Before, every build of the
  server checked once it had seen one conflict. Upstream: #33560.
- A build whose action conflict check didn't cover every top-level target, because it was
  interrupted or stopped by an error under `--nokeep_going`, makes the next build check again.
  Before, the next unchanged build skipped the check and could run conflicting actions. A conflict
  found under `--keep_going` is kept if the build is interrupted while it runs exclusive tests.
  Upstream: #33563.
- Target pattern evaluation applies each run of consecutive negative patterns in one pass over
  the targets, in `TargetPatternPhaseFunction` (targets to build and tests to run) and in
  `TargetPatternUtil` (`register_toolchains` and `register_execution_platforms`). Before, each
  negative rebuilt the whole set, so `//...` followed by 18k negatives spent 25-40 s on one
  thread. Results, their order and later positive patterns that add targets back are unchanged.
  Upstream: #32639 covers the build and test patterns; `TargetPatternUtil` is not filed.
- `--experimental_resolve_platform_aliases` (default off): a target platform named through an
  alias, in `--platforms` or as the `--host_platform` that an empty `--platforms` falls back to, is
  replaced by the platform the alias points to when configuration keys are built, before
  platform-based flags and platform mappings apply. Toolchain resolution and the exec transition
  already use the platform an alias points to, so a target reached through
  `@bazel_tools//tools:host_platform` and through the platform it names no longer gets two
  configurations. A mapping entry keyed by the alias no longer applies; the platform's own entry
  does. As before, an empty `--platforms` does not apply the host platform's own `flags` or
  mapping entry, so a host platform with those still differs from naming it in `--platforms`.
  Upstream: none
- Action, disk and remote cache keys differ between Windows with and without
  `--windows_enable_symlinks`, since symlinks to files are copies without it. Keys on other hosts
  and with the flag are unchanged. Not filed upstream yet.
- Without `--windows_enable_symlinks`, `ctx.actions.symlink(target_path = ...)` always creates a
  junction. Before, it copied an existing file, so the output depended on the build order. A file
  can't be opened through the junction, but runfiles trees contain a copy of it. Not filed upstream
  yet. Other `declare_symlink` outputs are restored from a cache in the same way; before, the action
  failed with "is not a symlink" if the target was an existing file.
- When the previous outputs of an action can't be deleted before it runs, Bazel destroys the idle
  persistent workers and deletes them again. On Windows a worker from an earlier build can run or
  have loaded such an output, for example when the tool behind a worker is rebuilt. Before, the
  action failed with `failed to delete output files before executing action ... (Permission
  denied)`. Upstream: none
- A JSON worker that closes its output between two responses ends the reading of its responses as
  a proto worker does. When the worker memory limit evicted an idle JSON multiplex worker,
  `--worker_verbose` printed "Could not parse json work request correctly" for it; it now prints
  that the worker closed its output stream. Output that ends inside a response is still reported
  as unparseable. Upstream: not filed yet.
- `--experimental_remote_cache_recheck_after=<duration>` (default 0, off): an action that missed
  the remote or disk cache at least this long ago is looked up once more after it has acquired
  local resources, right before it runs. With many jobs on few cores the wait can take minutes, in
  which another machine may have uploaded the result. A failed second lookup counts as a miss and
  ends the second lookups of that build, so a stalled cache doesn't keep blocking local resources.
  Covers the local, sandboxed and worker strategies, not dynamic execution. Not filed upstream yet.
- Build without the Bytes: if downloading some outputs of a cache hit fails, e.g. since a blob was
  evicted, and the action runs instead, the cached metadata of its other outputs is no longer used
  in place of the files it wrote. Before, later actions got outputs of two different executions if
  the action isn't deterministic. Not filed upstream yet.
- Remote repo contents cache on Windows: a repo can contain a name shaped like an 8.3 short name,
  such as the MSYS2 directory `grep-1~3.0-7`. It is only rejected if Windows could generate that
  name for another entry of the same directory. Before, every lookup of such a repo failed with
  "invalid remote repo tree node name" and the repo was fetched again. Not filed upstream; fixed
  on master by #31107, which doesn't check for other entries.
- Remote repo contents cache: Bazel waits to open a file of a cached repo while a download is being
  moved to its path. Before, reading a `BUILD` file while its repo was being materialized could
  fail on Windows with "The process cannot access the file because it is being used by another
  process". The same goes for checking whether an input has already been downloaded, which could
  overlap with the move of a cancelled download. Not filed upstream yet.
- On Windows, where Bazel can't measure the memory of worker processes, a worker that has run an
  action is no longer taken for dead at the next measurement. Before, the profiler and
  `--experimental_total_worker_memory_limit_mb` marked every such worker as killed within seconds,
  so the next action destroyed it and started a new process, as often as every 5 seconds. Not filed
  upstream yet.
- The worker strategy downloads the inputs of an action before it creates the runfiles trees of its
  tools, as the local strategy does. Before, on Windows without `--windows_enable_symlinks`, a
  runfile that was only in the remote or disk cache became a junction that can't be opened. Not
  filed upstream yet.
- With `--enable_runfiles` and `--nobuild_runfile_links`, the Windows launcher of `java_binary` and
  `sh_binary` passes on the runfiles manifest if the runfiles tree wasn't built. Before, it set
  `RUNFILES_DIR` to the missing directory. Not filed upstream yet.
- A file with paths written by `ctx.actions.write` is written again when path mapping is turned on or
  off for the action. Before, the action key didn't change, so an incremental build kept the paths
  of the previous build. Not filed upstream yet.
- A repo uploaded to the remote repo contents cache right after its fetch, which 9.4.0 then reads
  from memory (#32967), isn't injected if it also goes into the local repo contents cache. Its
  directory is moved there as before, instead of being downloaded again and copied file by file.
  Not filed upstream yet.
- `repository_ctx.watch` with several labels fetches their repos in parallel, without materializing
  them. The fetched repo records that they were requested together, so the marker file and the remote
  repo contents cache also check them in parallel. Before, both fetched the repos that a repo
  depends on one after the other, even on a cache hit. In a marker file, a `+` precedes each input
  requested together with the one before it. A Bazel without this patch fetches such a repo again.
  Not filed upstream yet.
- A command that fails since the remote cache lost files of a cached repo, or became unreachable
  while they were read, is always retried and fetches the repo again. Before, the retry depended on
  the exit code of the error, which got lost if the files were read by `path` in a module extension
  or repo rule ("Failed to materialize remote repo ... is no longer available in the remote cache"),
  or while loading the target of an `alias`. `query` and `mod` aren't retried, but exit with code 39
  and the next command fetches the repo. Not filed upstream yet.
- Target and aspect completion events that later commands replay download their outputs with the
  running command's prefetcher. Before, the server kept the remote input fetcher and Merkle tree
  cache of every command that completed a target, and uploading a replayed output to the build
  event service or `--disk_cache` failed with "Received interrupt while fetching file".
  Upstream: not filed yet.
- A path inside a local repo contents cache entry is rooted at the entry directory, as paths under
  the output and install bases are, since an entry never changes. Before, every file of a cached
  repo had a real path and file state nodes up through the cache directories to `/`; a fully cached
  rules_dx build retains 5% less heap. Upstream: none; master keeps cached repo files under
  `external/<repo>` instead (#32446).
- The exec transition no longer appends `-g0` to `copt` and `cxxopt`; it takes them from
  `--host_copt` and `--host_cxxopt` only, as it does `conlyopt` and `linkopt`. Before, an exec
  compile never had the command line of the target compile of the same source, so a library used
  by a tool and by a target was built twice. Pass `--host_copt=-g0` to build tools without debug
  information as before. Upstream: not filed yet; the TODO it removes pointed at #24545.
- A lookup in the remote repo contents cache gives up its Skyframe thread while it waits for the
  remote cache, so lookups of independent repos overlap no matter how many CPUs there are. Before,
  at most `--loading_phase_threads` lookups, by default one per CPU, ran at once, each blocked for
  several round trips. At most `--remote_max_connections` of their requests are in flight at once,
  and `--remote_timeout` for a request starts when it is sent, so requests that wait for others
  don't time out and mark the remote cache unreachable. Requests that finish a lookup that found
  its repo go first, so few lookups hold the contents of a repo at once. Upstream: none for the
  thread release, which master has as #33260; the request limit is not filed yet.
- The upload of a repo to the remote repo contents cache shares the `--remote_max_connections`
  limit with lookups, so all their requests together stay within it. Before, an upload sent a
  request for every missing file at once. Waiting lookups go first and uploads take at most half
  of the connections, so lookups never wait for uploads while they use less than the other half.
  Upstream: not filed yet.
- A glob in a repo that is up to date on disk sees the files of a repo held in memory through a
  symlink into it, e.g. one made by `repository_ctx.symlink` from a path in that repo. Reads below
  external repos resolve symlinks into repos held in memory and are served from memory, and a
  source directory reached through such a symlink, or holding one at any depth, has the targets
  materialized for local actions. Before, the glob followed the symlink on disk into a directory
  that only holds the prefetched files of that repo, e.g. after a garbage collection of the local
  repo contents cache or a reboot, and failed with "glob pattern ... didn't match anything".
  Resolution only runs while a repo is held in memory. A stat or readdir in a native repo costs no
  more syscalls than before once its directory is resolved, as the lstat that finds a symlink is
  the result for anything else; reads of file contents cost one extra lstat. Resolved directories
  are cached per command and record the generation of each repo they read. A change through the
  file system, a repo injection, materialization or eviction, a `repository_ctx.execute` and the
  end of a fetch bump the generation of the affected repo after the change, so concurrent reads
  can't cache a stale result. Upstream: not filed yet; related to the TODO about symlinks across
  the backing file systems (#30160).
- Reading back a tree artifact that an action materialized as a symlink to another directory, like
  a symlink action to another tree artifact, no longer sets the output permissions on the target
  directory and its files. Before, that made another action's output read-only while a prefetch
  was writing into it, and every remaining download into it failed with "<path> (Permission
  denied)". Not filed upstream yet.
- When a spawn is cancelled while its Merkle tree thread builds a tree artifact or runfiles subtree
  that other spawns joined, the interrupt now reaches the subtree computation as an interrupt, and
  the computation finishes on the pool for the spawns that joined it. Before, reading input
  metadata turned the interrupt into `IllegalStateException: java.lang.InterruptedException`,
  which failed the joined spawns. Not filed upstream yet.
- `subpackages()` no longer returns a directory that `.bazelignore` or `ignore_directories()` in
  `REPO.bazel` excludes, and `glob(exclude_directories = 0)` no longer returns such a directory
  either, as Skyframe globbing already didn't. Before, the non-Skyframe glob that package loading
  runs on a glob cache miss didn't descend into the ignored directory but still returned it, so a
  label built from `subpackages()` named a package Bazel considers deleted. Backport of
  bazelbuild/bazel#31832 (fixes #31831). Drop once a Bazel release carries it.
- Open upstream PRs: #33136, #33172, #33173, #31046, #31309, #31592, #31301, #30789, #33253,
  #33254, #33304, #33323, #33373, #33406, #33408, #33409, #33412, #33100, #33187, #32470, #33171,
  #33095, #33089, #33445, #31730, #33554, #33555, #33560, #33563, #31832.
