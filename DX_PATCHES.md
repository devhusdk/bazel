Patched Bazel 10.0.0rc4. Bazelisk: put `devhusdk/<tag>` in `.bazelversion`.

The build label of release `10.0.0rc4-dxN` is `10.0.0rc4-dxN`. Bazel's `bazel_compatibility` check
reads it as release 10.0.0 with the suffix `rc4-dxN`.

Base: the upstream release candidate 10.0.0rc4 (tag `10.0.0rc4`).

This fork carries only general fixes and improvements: commits from upstream master that 10.0.0rc4
doesn't have, open upstream PRs, and fixes still to be filed upstream. None of them is specific to
one project. Fork-only files: this one and `.github/workflows/dx-release.yml`.

## From upstream master

Cherry-picked as they are; drop each once a release carries it.

- Intern flag alias maps in CoreOptions (5d8de659ad).
- Remote executor read output stream (#31880).
- Keep CRLF line endings when patching a file (#32511).
- Ship the ProGuard allowlister with java_tools (#32318).
- Guard the targets of symlink actions against rewinding (#32517).
- Skip the WSL bash.exe and detect Git for Windows when BAZEL_SH is unset (#32509).
- Add ObjectToIntMap (2269710673).
- Change-prune repo definitions (#32793).
- Compute compact execution log entries outside the global lock (#32637).
- Set JACOCO_MAIN_CLASS in the Windows Java launcher (#32480).
- Snapshot repo contents cache trash before releasing the GC lock (#31519).
- Route `System.nanoTime()` calls through `BlazeClock` (#32694).
- Deduplicate resolved execution platforms after alias expansion (62b93b56d1).
- Resolve children of remote source directory inputs through their parent artifact (#32833).
- Only fetch `@local_config_winsdk` when a resource compiler is needed (#33062).
- Retry deleting the working directory of a repo rule or module extension (#33092).
- Retry failed module extension implementations on the next build (#33115).
- Materialize buildozer before running it in `bazel mod tidy` (#32998).
- Stop remote cache checks from waiting on input uploads (#32772).
- Tolerate a concurrent directory create in the Windows MakeDirectories (#33086).
- Preserve trailing dots and Unix backslashes in cached repository filenames (#31107).
- Treat local repo contents cache entries without contents as misses (#33102).
- Analyze `toolchain_type` targets without a configuration (#32216).
- Free the Skyframe thread while a remote repo contents cache lookup waits (#33260).
- Give the remote downloader its own circuit breaker (#33106).
- Don't reopen a LazyFileOutputStream after close (#33104).
- Report a clear error when the repo contents cache lock can't be acquired (#33098).
- Take the hidden lockfile out of Skyframe (#33334).
- Replace the tree artifact directory when reusing a deduplicated spawn's outputs (#33412).
- Root the real paths of cached repo files at their repo contents cache entry (#32391) and keep
  them stable (#32446).
- Don't reload packages whose BUILD and .bzl files were rewritten unchanged (#31563), with the
  computed file digest cache it needs set up for every command (#32887, f09cb507af) and its larger
  default size (#32975). The tests of #32446 rely on it.
- Expand registered toolchains once instead of per configuration (#31592).
- Deflake the upload cancellation tests of RemoteTests (#31283, 932dc25974).
- Make `repository_ctx.watch()` and `module_ctx.watch()` variadic (#32831, picked for 10.0.0 as
  #33117 after rc4).

## Open upstream PRs

One commit per PR, its head adapted to 10.0.0rc4 where needed.

- Remote repo contents cache: keep files and symlinks in place while prefetching them (#31442),
  reproduce symlink loops (#31444), only cache repos whose symlinks can be reproduced on the local
  file system (#31446), don't add repos whose root is a symlink (from #31452).
- Create the parent directory of a prefetched output symlink (#33004, fixes #33003).
- Recreate directories of empty tree artifacts on action cache hits (#32474).
- Don't crash when rewinding is asked to recover a lost repo file (#33099).
- Stop using the remote repo contents cache once the remote cache is unreachable (#33089, fixes
  #32930).
- Propagate analysis failures of toolchains with `--allow_analysis_failures` (#33095, fixes #32421).
- Use the actual target's key when an aspect follows an alias (#33171).
- Remote downloader: check the blob digest before reading the blob (#33187).
- Retry replacing `server_info.rawproto` when access is denied (#33445, fixes #33444).
- Skip gcov in `collect_cc_coverage.sh` when there are no `.gcda` files (#33100).
- Garbage collection for the repository cache; lookups and stores no longer recreate or age
  entries (#33000).
- Filter toolchain declarations by requested type (#31046).
- Repo contents cache GC: collect directories without recorded inputs (#33308), delete entries no
  running command uses (#33172), `--repo_contents_cache_gc_max_size` (#33173).
- Propagate analysis phase flags to the no-config configuration (#31309).
- Path mapping support for `cc_common` (#30789).
- Reset `--allow_analysis_failures` in the exec transition (#33254).
- Skip `select()` branches set to None in the `values` check (#33304, fixes #33303).
- Delegate `select()` key visibility to symbolic macros (#33302).
- Redact credential flags in `--announce_rc` output (#33373, fixes #33372).
- Reduce the per-input cost of Merkle trees (#32679) and reuse external subtrees (#33353),
  reimplemented in one commit; the faster hex encoding and the benchmark of #32679 aren't carried.
- Run path mapped spawns on Windows in a hard link execroot, the `hardlink-sandbox` strategy
  (#33406, fixes #33405).
- Resolve each external parent directory once per prefetcher (#33493).
- Only mark repo contents cache entries as used in commands that analyze (#33448), adapted to the
  entry leases of #33172.
- Fix query crashes on a failing module extension (#33494).
- Wait for a server that is shutting down instead of killing it (#33495).
- Avoid invalidating unchanged symlinks to trusted remote outputs (#31730).
- Action conflict checks: reuse one thread pool in FilesystemValueChecker (#33554), remember
  several conflict-free top-level key sets (#33555), reset `foundActionConflictInLatestCheck`
  after a conflict-free check (#33560), redo an incomplete check in the next build (#33563).
- Remove the targets of a negative pattern without rebuilding the set (#32639).
- Always create a link for an unresolved symlink on Windows (#33613).
- Don't keep remote metadata of outputs if downloading a cache hit fails (#33611).
- Download a worker's inputs before creating its tools' runfiles trees (#33619).
- Windows launcher: use the manifest if the runfiles tree wasn't built (#33620).
- Download outputs of replayed completion events with the running command's prefetcher (#33621).
- Exclude ignored directories from GlobCache directory and subpackage results (#31832, fixes
  #31831).
- Key persistent workers on the paths of their tool files (#33642, fixes #33641).
- Reject Starlark flags from packages with errors in platform `flags` and platform mappings
  (#33661).

## Not filed upstream yet

- Every remote call of the remote repo contents cache fails after `--remote_timeout`, even if it
  is stuck outside a gRPC call; the repo is then fetched and the remote repo contents cache is
  skipped for the rest of the command.
- Drop stale remote metadata when an action rewrites an output locally after its spawn.
- Wait for materializations that outlive their callers before deleting a repo, so a refetch
  doesn't fail with "Directory not empty".
- Install base GC collects `<md5>.tmp.*` extractions that a killed client left behind.
- Key the remote, disk and action caches on whether symlinks are emulated with copies (Windows
  without `--windows_enable_symlinks`).
- Release idle workers when an action's outputs can't be deleted (Windows).
- Remote repo contents cache: don't open a repo file while it is moved into place (Windows).
- Include path mapping in the key of the action that writes args to a file.
- Fetch a repo again when the remote cache has lost its files: commands end with the exit code for
  lost remote files, so the retry fetches the repo again. This covers reading a file and
  materializing a repo for `ctx.path`.
- Keep unmeasurable workers alive on Windows instead of taking them for dead.
- Declare the build event stream's `TopLevelTargetsMatchStatus` proto with `syntax = "proto3"`
  instead of `edition = "2023"`, so code generators without editions support, such as prost, can
  read the BEP again. The open enum keeps its wire and JSON form.
- Resolve symlinks into in-memory repos when reading external repos.
- Deduplicate path mapped spawns also when results don't reach the cache or there is no cache.
- Don't chmod another directory through a tree artifact's root symlink.
- Keep interrupts as interrupts while building shared Merkle subtrees.
- Load all Starlark flags of a command together, so flags in different repos share one fetch
  round (devhusdk/bazel#119, events fix devhusdk/bazel#121). Not to be filed: bazelbuild/bazel#33354
  from another author parses them in one Skyframe evaluation, and #33661 keeps that rejecting flags
  from packages with errors. #33354 doesn't apply to 10.0.0rc4, which still has scoped flags; take
  it instead of this once the base has it.

## Dropped on 10.0

Carried on 9.4.0-dxN, not here:

- Already in 10.0.0rc4: the Windows `sh_binary` launcher bash fix, the JSON worker output parse
  fix, the idle server ping fix, and the earlier master cherry-picks that rc4 contains.
- Closed upstream: treat remote repo contents cache hits with lost files as misses (#33001), skip
  only the repository cache entries in use (#33323), Merkle subtree keying by exec path and
  contents (#33408, #33409), MSVC params file quoting (#31570), lockfile write invalidation
  (#33136).
- Covered by a carried PR: removal of empty repo contents cache hash directories (#33310, part of
  #33172 here); the old-layout and command-end size limit of the repo contents cache GC.
- Needs master-only sandbox code: keep unchanged input copies in the Windows worker sandbox
  (#33113).
- Project-specific flags and policies: `--rules_dx_requires_patched_bazel`,
  `--experimental_analyze_toolchain_declarations_once` (the fork's gate for #31301),
  `--experimental_static_exec_baseline` (#33184), `--shell_executable_target` (#33403),
  transitions on `--experimental_generate_llvm_lcov`, `--experimental_use_llvm_covmap` and
  `--experimental_strict_java_deps` (general version: #33253),
  `--experimental_exclude_xcode_from_exec_config`, `--experimental_resolve_platform_aliases`,
  no `-g0` in the exec transition, `--experimental_repo_contents_cache_read_only` and shared
  identical entries (#33528), `--repo_contents_cache_gc_keep_recent` and
  `--repo_contents_cache_gc_min_free_space`, holding entry locks only during commands, the
  low-local-priority queue and local resource reservation, the remote cache recheck after a long
  wait, refusing cached downloads, the disk cache write limit, the remote repo contents cache
  request and upload limits, in-memory reuse of remote repo contents cache hits across commands
  and their storage in the local repo contents cache and disk cache, Windows worker sandbox hard
  links, hardlink-sandbox execroot reuse, glob match digests, parallel watched repo checks,
  download cache GC at command end, subpackage lookups answered by globs (devhusdk/bazel#115),
  concurrent `xcode_configure` queries (moved to apple_support#722), and the 8-way sharding of
  `remote_repo_contents_cache_test`.
