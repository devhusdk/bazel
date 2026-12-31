Patched Bazel 10.0.0 (the `release-10.0.0` branch). Bazelisk: put `devhusdk/<tag>` in
`.bazelversion`.

Releases are tagged `10.0.0-dxN`, which Bazelisk accepts; the build label is the tag. Bazel's
`bazel_compatibility` check reads it as release 10.0.0 with the suffix `-dxN`. Up to dx8, releases
were based on 10.0.0rc4 and tagged `10.0.0-rc4dxN`.

Base: the upstream tag 10.0.0rc5 (220b36d59e). dx10 and dx11 were based on the branch
`release-10.0.0` at 3aa13ffe25, 26 commits before it.

This fork carries only general fixes and improvements: commits from upstream master that the base
doesn't have, open upstream PRs, and fixes still to be filed upstream. None of them is specific to
one project. Fork-only files: this one and `.github/workflows/dx-release.yml`.

Binaries: linux-x86_64, linux-arm64, windows-x86_64 and windows-arm64. There is no darwin-x86_64
binary after dx14 and no darwin-arm64 binary after dx15.

## From upstream master

Cherry-picked as they are; drop each once a release carries it.

- Intern flag alias maps in CoreOptions (5d8de659ad).
- Set JACOCO_MAIN_CLASS in the Windows Java launcher (#32480).
- Print wide strings in the Windows launcher with `%ls` (8274078843). Without it, a launcher built
  with `_CRT_STDIO_ISO_WIDE_SPECIFIERS`, which libc++ needs, prints one character of each path. The
  commit also keeps singlejar off `_fwrite_nolock` in MinGW builds without the UCRT.
- Deduplicate resolved execution platforms after alias expansion (62b93b56d1).
- Retry deleting the working directory of a repo rule or module extension (#33092).
- Tolerate a concurrent directory create in the Windows MakeDirectories (#33086).
- Preserve trailing dots and Unix backslashes in cached repository filenames (#31107).
- Treat local repo contents cache entries without contents as misses (#33102).
- Give the remote downloader its own circuit breaker (#33106).
- Don't reopen a LazyFileOutputStream after close (#33104).
- Report a clear error when the repo contents cache lock can't be acquired (#33098).
- Download source directories in the runfiles of top-level targets from the remote repo contents
  cache (#31473), so that `bazel run` finds them. 9.4.0 has it.
- Deflake the upload cancellation tests of RemoteTests (#31283, 932dc25974).
- Use unique in-process server names in each RemoteModuleTest test case (adc5f21176).
- Run remote_repo_contents_cache_test in 25 shards (cfcfebb5eb has 8, for fewer tests), and the tests
  for lost repo files, which were split off from it, in 4.
- Bound the backlog of asynchronous sandbox deletions to 256 trees (#31886); past that, an action
  deletes its own tree.
- Store targets in in-memory sandbox stash contents relative to the exec root (#32392).
- Update a stash's in-memory contents before moving it (545428cda1). A move changes the ctimes of a
  directory on APFS, so without this the update above lists every directory again on the action
  thread on macOS.
- Hand Skyframe's dirty keys to the evaluator when all of them are deleted (#32506).
- Keep no `Depset`s in computed template substitutions (#32895).
- Reuse the maps of a finished Skyframe evaluation (#32870).
- Reuse dirty dependency sets when a Skyframe node is reevaluated in part (#32499).
- Intern the sets of transitive packages (#32896). Adapted: the base's sets have no owner, so the
  method is called `internSet` and doesn't check for one.
- Add the missing BUILD target for proc_stat_parse_test.cc (b12cdbd00b).
- Treat recorded inputs with a malformed path as unparsable (2656c1ed3d). Without this, a marker
  file with the right hash and a damaged entry crashes the server instead of causing a new fetch.
  The same for an invalid escape such as `%zz` in the excludes of a watched tree (#33925, issue
  #33906).
- Don't depend on each discovered input that is also a scheduling dependency (92bf1f5ae7). Without
  include scanning, a C++ compile action requested every header its dependencies declare, one
  Skyframe edge each, before it compiled. It now uses its edge to the nested set of those headers.
  With include scanning, the headers the scanner finds keep an edge each. The action cache stores
  the two kinds of inputs apart, so a cache hit after a server restart adds no edges for the
  headers in the nested set. An action that is evaluated again after such a hit, for example
  because a shared header changed, still requests each recorded header, as in the base. The base
  reverted the previous fix (#31767, #31882) because of its cost: it built a new nested set for each
  action. This one doesn't. Adapted: the base's action cache has string keys and no delta encoding,
  so its format gets a version of its own, 2601. The first build after switching from or to a Bazel
  without this starts with an empty action cache. Not measured here. Replaces the early version of
  the fix that 9.4.0-dx47 carried.
- Map the param file path in the arguments of a path mapped C++ compile (682fe1bf167e), with the
  test of #32628. The sandbox has the file below `bazel-out/cfg`, so clang-cl didn't find it.
- Store no `.` and `..` entries in in-memory directories (aa05f0978b, 5c2dd1f60b), which #33745
  below builds on.
- Exit with code 36 when `cquery` or `aquery` can't write its output (2fdf7482edd). `--keep_going`
  hid the error, and a streamed `aquery` could hang. Adapted: the base doesn't have #32115, so its
  output keeps its encoding, and the part of #32115 without which `--output=jsonproto` of `aquery`
  hides write errors is included. The tests of `--max_query_expression_depth`, which the base
  doesn't have either, are left out.

The base has the other master commits that dx8 picked: #31880, #32511, #32318 (through #33336),
#32517, #32509, #32793, #31519, #32694, #32833, #33062, #33115, #32998, #32772, #32216, #33260,
#31563 with #32887 and #32975, #32831 (as #33117), #31609 (as #32943), and the fix for a negative
`--cache_computed_file_digests` (f09cb507af). It also has #31592 (as #33752), which dx9 picked, and
waits for all Merkle subtrees before it reports a failed one (#32567, as #33541).

10.0.0rc5 brought these, which dx11 or the first builds of dx12 picked:

- Compute compact execution log entries outside the global lock (#32637, as #33145), with
  ObjectToIntMap.
- Take the hidden lockfile out of Skyframe (#33334, as #33878).
- Replace the tree artifact directory when reusing a deduplicated spawn's outputs (#33412, as
  #33538). rc5 does this only on Windows; other systems replace an empty directory by the rename.
- Keep the real paths of files in cached repos stable (#32446, as #33868), which replaces #32391.
- Don't path map the workspace status files (#33156, as #33753).
- Close an action's stdout and stderr files before a postprocessing restart (#33503, as #33574).

## Open upstream PRs

One commit per PR, its head adapted to the base where needed.

- Repo contents cache GC: make read-only entries with identical contents share one copy (#33528).
  Goes on top of #33316 and `--repo_contents_cache_gc_min_free_space` below. Unlike upstream, it
  runs after the size limit and goes on hashing an entry where it was interrupted, and both the size
  limit and the free space limit keep or delete all entries that link a shared copy together. The
  check for free disk space (#33899) counts a shared copy once and first deletes those that no entry
  links anymore. Read-only entries are in `dx1/_read_only_<hash>` and shared copies in
  `dx1/_shared`.
- The entries of the repo contents cache live in the layout directory `dx1`. Upstream uses `v2`
  (#33172) and may use `v3` later with another protocol, so the fork has a name of its own. Earlier
  releases used `v2` (9.4.0-dxN from dx7 on with per-entry `.lock` files, 10.0.0rc4-dx1 to dx5 with
  leases) and `v3`, whose servers keep files they need in the trash, which this one deletes. Such
  releases can use the same cache path, but don't share entries with this one, and it neither
  deletes nor counts theirs. Delete `v2` and `v3` by hand once no Bazel that uses them is left.
- Repo contents cache GC: collect directories without recorded inputs (#33308), delete entries no
  running command uses (#33172), `--repo_contents_cache_gc_max_size` (#33173). No time limit decides
  what is still needed: every file that a command may need is protected by its lease, a command
  marks the entries its repos link as used once when it ends, and garbage collection releases its
  lock after each hash or deletion.
- Lease the entries that repos still link in the repo contents cache of an earlier
  `--repo_contents_cache`, also if the cache is disabled now, so that another server's garbage
  collection keeps them while a command uses them (#33172). The earlier cache can be in a
  subdirectory of the current one, or be the same one under another name, such as a symlink to it.
  The limits on the size and the free space compare what repos link by the ID of the entry, so they
  recognize it under another name of the cache too.
  An entry in a cache that can't be locked, such as a read-only one, is used without a lease.
- Remote repo contents cache: keep files and symlinks in place while prefetching them (#31442),
  reproduce symlink loops (#31444), only cache repos whose symlinks can be reproduced on the local
  file system (#31446), don't add repos whose root is a symlink (from #31452). Beyond the head of
  #31444, the fork never treats symlinks at or above the `external` directory as part of a repo,
  recognizes loops through growing paths, reproduces chains with as many symlinks as any OS follows
  and plants symlinks to directories with that type.
  Beyond the head of #31446, the keys of cached repos also depend on whether symlinks to
  directories are created as junctions, and symlinks are only followed if none leaves the repo.
- Create the parent directory of a prefetched output symlink (#33004, fixes #33003).
- Link runfiles directories that aren't on disk yet with junctions on Windows (#31423, closed as
  stale), and replace the links that earlier versions made with the wrong type.
- Find inputs that are only known by their metadata when their parent directory is missing locally
  (#32453, fixes #32451). Action cache hits don't recreate output directories, so symlink actions
  and inputs that Bazel reads itself, such as `.jdeps` files, failed with "No such file or
  directory". The fork adds tests for those reads.
- Recreate directories of empty tree artifacts on action cache hits (#32474).
- Don't crash when rewinding is asked to recover a lost repo file (#33099).
- Stop using the remote repo contents cache once the remote cache is unreachable (#33089, fixes
  #32930).
- Propagate analysis failures of toolchains with `--allow_analysis_failures` (#33095, fixes #32421).
- Use the actual target's key when an aspect follows an alias (#33171).
- Remote downloader: check the blob digest before reading the blob (#33187).
- Delete the `server_info.rawproto` of a killed or crashed server before the new one starts
  (#33445, fixes #33444). On Windows, the new server exited if the client had the old file open.
- Skip gcov in `collect_cc_coverage.sh` when there are no `.gcda` files (#33100).
- Garbage collection for the repository cache; lookups and stores no longer recreate or age
  entries (#33000). A command locks only the entry it reads or writes, so garbage collection
  doesn't wait for all servers to be idle. The idle delay is that of
  `--repo_contents_cache_gc_idle_delay`; #33000 and #33989 still have a flag of their own for it.
- Filter toolchain declarations by requested type (#31046), adapted to the base's
  `--incompatible_restrict_non_root_registrations` (#33581): the key of the registered toolchains
  has both the requested type and the module that owns it. A fork addition follows aliases without a
  `select()` to the declared type (#34000, stacked on #31046). Without it, #33336, which makes the
  C++, Java and Python types in `@bazel_tools` aliases, brings every declaration of those types back
  into each configuration.
- Propagate analysis phase flags to the no-config configuration (#31309, by Fabian Meumertzheim).
- Path mapping support for `cc_common` (#30789).
- Reset `--allow_analysis_failures` in the exec transition (#33254).
- Skip `select()` branches set to None in the `values` check (#33304, fixes #33303).
- Delegate `select()` key visibility to symbolic macros (#33302).
- Redact credential flags in `--announce_rc` output (#33373, fixes #33372).
- Reduce the per-input cost of Merkle trees (#32679) and reuse external subtrees (#33353),
  reimplemented in one commit; the faster hex encoding and the benchmark of #32679 aren't carried.
- Compare the paths of path mapped inputs without mapping them again on each comparison (#33588),
  and reuse the leaf table when flattening a `NestedSet` (#34023, on top of the merged upstream
  commit 8a1fc7d99e3).
- Reuse external Merkle subtrees for path mapped spawns too (#34123, issue #34122, extends #33353). A
  subtree with a file that is mapped to a different path isn't reused.
  The garbage collector drops unused subtrees when the heap fills up, instead of the fixed limit of
  #33353.
- Build fewer intermediate paths for each spawn: map output paths in one step (#32504), reuse
  directory names in `PathCanonicalizer` (#34022, on top of the merged #32970), resolve a path once
  when classifying external files (#33697), don't map tree artifacts again for each discovered
  header (#33694), keep the paths of `.d` files relative (the first commit of #32737) and don't
  create package identifiers for discovered headers (the merged #32968). In #33697, the parent of the
  repo contents cache is still classified as part of it.
- Run path mapped spawns on Windows in a hard link execroot, the `hardlink-sandbox` strategy
  (#33406, fixes #33405).
- Resolve each external parent directory once per prefetcher (#33493).
- Only mark repo contents cache entries as used in commands that analyze (#33448), adapted to the
  entry leases of #33172.
- `--experimental_repo_contents_cache_read_only` (#33316): make the repos that move into the repo
  contents cache read-only. If that fails, the files it changed get their old modes back and a
  warning is shown. Off by default. Goes on top of #33172.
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
- Exclude ignored directories from GlobCache directory and subpackage results (#31832, fixes
  #31831).
- Skip package lookups that globs already answer (#33654, fixes #33653), reworked: the PR's head
  checks directory listings instead of the states of the BUILD files, so it can miss that a BUILD
  file was added to a fetched repo, and it fails on a subpackage that can't be listed.
- Only treat inputs as lost if the cache can't provide them and report why (#33821, issue #33842;
  idea from #30759, which lets the build fail when the cache is unavailable, while this one still
  recreates the inputs).
- Reject Starlark flags from packages with errors in platform `flags` and platform mappings
  (#33661).
- Follow symlinks from native repos into cached repos in the overlay (#31497, fixes #32346), on
  the `hasExactSymlinkTarget` API of 10.0.0rc4, which the fork keeps beside the base's
  `readSymbolicLinkRaw`. Unlike the PR, which compares node IDs, the fork resolves such paths
  itself, component by component like the OS does, also through symlinks outside the `external`
  directory, and materializes every cached repo on the way. It also handles other spellings on
  case-insensitive file systems, file copies, special files and extended attributes.
- Wait for materializations that outlive their callers before deleting a repo (#33734, fixes
  #33733). Without it, refetching a repo can fail with "Directory not empty", or leave a marker file
  behind that makes a deleted repo count as up to date.
- Fix modification times for standalone gzip extraction (#32327). Without it, extracting taplo's
  `.gz` fails with "Invalid argument".
- Replace the hardcoded `-g0` of the exec transition with toolchain features (#29048, fixes #13308
  and #24545). Toolchains that don't take `-g0` (clang-cl) or set debug info themselves are no
  longer overridden; rules_cc 0.2.30 and later add `-g0` in exec configurations through its
  `exec_cfg` feature. Replaces the fork's patch that left out `-g0`;
  `CppSysrootTest.testExecCoptsAreTheHostCopts` is the fork's test for it.
- Key configurations by the platform an alias in `--platforms` points to (#33736, fixes #33735),
  so an alias and its platform no longer get conflicting configurations with one output
  directory. Replaces the fork's `--experimental_resolve_platform_aliases`, by default. A
  `platform_mappings` entry that sets `--platforms` itself keeps its platform.
- With the legacy platform-in-output-dir heuristic, the default, a configuration whose platform
  isn't the baseline's has the platform label in its `-ST-<hash>` unless an
  `--override_platform_cpu_name` entry names it (#33760, fixes #33759). Same-named platforms
  (`@llvm//platforms:linux_x86_64`, `//tools/platforms:linux_x86_64`) no longer share an output
  directory and conflict; the baseline platform keeps the bare name.
- Report a failed repo fetch behind a source symlink as an I/O error (#33758, fixes #33757),
  not a crash with exit code 37.
- Keep no completion contexts in Skyframe: replayed target and aspect events rebuild theirs from
  the graph (#32757). Its author measured 14.97 GiB of live heap before and 10.90 GiB after, with
  72,138 top-level targets. A replayed event also gets its file system, and with it the prefetcher,
  from the running build's output service, so our closed #33621 isn't needed; its test is kept.
  The test depends on `actions`, because the base has no `completion_context` target.
- Store blobs that the remote cache inlined in an action result in the disk cache too, so its
  entries also work without the remote (#33676).
- Sync disk cache writes on Windows, where flushing needs a writable handle, so a crash leaves no
  empty or cut-off entries (#33649). Writing 1000 files of 20 KB takes 1.8 s instead of 0.9 s.
- Compensate for threads that wait on repository workers (#33285, adapted), with tests. A fetch
  holds one of the `--loading_phase_threads` while it extracts an archive or does other work that
  doesn't free the thread. The pool now adds up to one spare thread per loading thread, so at most
  twice as many fetches do such work at once. A spare thread stays busy after the wait while there
  is work, so twice as many threads can analyze too. The fork also covers evaluations that create
  their own pool, such as those of `bazel fetch` and of target patterns. Query resolves its patterns
  with 200 threads whatever the flag says, so up to 400 of its fetches can now do such work at once.
  Programs of `execute` hold no thread and don't count the spares, see "Free the Skyframe thread"
  below. `execute_wasm` (experimental, off by default) has no such limit: up to twice as many
  modules can now run at once, inside Bazel's own process. Each may use `memory_limit` bytes, by
  default 64 MiB.
  Measured before programs freed their thread: the median time from the first to the last fetch fell
  from 7.1 s to 6.7 s on a runner with 4 CPUs (devhusdk/bazel run 50983437881, 5 rounds, 8 archives
  of 300 MB and 200 small ones).
- Let the remote worker of the integration tests pick its own ports and report them (#33708). The
  tests looked for a free port first, which a Bazel server of a parallel test could take or already
  hold on `[::1]`; Bazel then sent its remote requests to that server. `remote_worker_test` is the
  fork's test for it. It is a medium test, so that a worker that hangs in both of its cases fails
  them with its output, after 120 s each, before the test's limit of 300 s.
- Move a fresh fetch into the local repo contents cache before uploading it to the remote one
  (#32656). The upload makes the overlay serve the repo from memory, so with both caches on the
  move failed and Bazel copied and hashed every file instead. Adapted: the entry is still recorded
  as used (#33448) after the move and before the upload.
- Build only the attributes a Starlark transition can read (#33295, adapted), with tests. A rule or
  attribute transition was a different one for each target, because it held all attributes of its
  target, so its cached result was hardly ever reused. Now it holds only the attributes its function
  reads from `attr`; for a function that passes `attr` on, still all of them. An attribute
  transition also holds all of them if any value it reads isn't a string or a boolean.
- Never share an ongoing Merkle tree computation between source directories at different paths
  (#33792, fixes #33773). A source directory and its only subdirectory have equal metadata, as do
  directories with the same mtime when source directories aren't tracked, so two actions that were
  prepared at the same time could swap their subtrees and store results under the wrong remote and
  disk cache keys. The digest of a source directory is the one that upstream computes. Up to dx14 the
  fork changed it instead, which missed one change that upstream notices: a symlink inside the
  directory that is pointed at another directory with the same contents and an empty directory in it.
  The fork's test for a crafted file with the bytes of a `DirectoryFileStateValue` went with it.
- Write the source directories of repos kept in memory to disk once per command instead of once per
  local action (#32153, fixes #32416). Ported without its symlink part, which the fork's own check
  in `plantSymlink` covers. The fork's follow-up commit makes the write hold the materialization
  locks, so that a repo isn't deleted or injected again while its files are being written. A file
  that something other than Bazel deletes or modifies during a command, such as an unsandboxed
  action, is restored by the next command, not by the next action.
- Invalidate a package when the matches of any of its globs change (#33741). The `GLOBS` node only
  kept the union of the matches, so when a file that two globs match became a directory and one of
  them excludes directories, an incremental build reused the package with the target of the old
  match. The node now keeps a digest over the sorted matches of each glob instead of every path.
  Replaces the fork's own digest of the union (devhusdk/bazel#131), which had this bug too.
- Prefer IPv6 in the integration tests on macOS only if there is a route to IPv6 addresses (Python:
  #33836, shell and Java: #33923). macOS lists a default route for each tunnel interface, so tests
  that need the registry failed with "No route to host" on GitHub's macOS runners.
- Share the fetched repos between the methods of launcher_test and bazel_windows_symlinks_test. Since
  the test harnesses disable the repo contents cache (#31263), each Java method extracted the JDKs
  again, and the tests took up to 893 and 809 of their 900 seconds on Windows.
- Split launcher_test by the language of the launcher: launcher_java_test, launcher_python_test and
  launcher_shell_test run beside it. Its 17 methods each have their own server and ran in a row.
- Patch rules_python 1.9.3 for Bazel's own build and the Python integration tests: on Windows its
  build_data_writer.ps1 took 12 to 19 seconds for each Python target, as PowerShell analyzed all
  installed modules to find the first command. Drop it with rules_python 2.6.0.
- `bazel mod tidy --diff` (#31160, closed as stale, fixes #24263): print a diff of the module files
  that `tidy` would change, included ones too, and say whether `MODULE.bazel.lock` would change,
  without writing any of them. The exit code is 1 if something would change and 2 or more after an
  error. The lockfile change is only reported on stderr, without a diff. Adapted: the base keeps the
  hidden lockfile in a cache (#33334), which `BazelRepositoryModule` now gives to
  `BazelLockFileModule`, as the commands couldn't depend on that module otherwise. A fork addition
  tests that the diff can be applied and gives the files that `tidy` writes.
- Allocate the inodes of cached repos in memory on first lookup (#33745). Goes on top of the two
  master commits that drop the `.` and `..` entries. Adapted: injecting a repo again only replaces
  its tree in memory and keeps the files it has downloaded if its contents are the same.
- Leave room for the server's heap in the default memory for local actions (#34116, issue #34115).
  They got 67% of the RAM whatever `-Xmx` was, so with a heap of half the RAM the two added up to
  more than there is. The default is now what the heap leaves, between 33% and 67% of the RAM.
  `--local_resources=memory=` still overrides it, and `--experimental_memory_load_scheduling` keeps
  the 67%. Adapted: the base doesn't have `BuildRequestOptionsTest`, which the PR changes too.
- Don't read all earlier deps of a repo fetch again at each of its Skyframe restarts (#34085, issue
  #34084). A repo rule that reads or lists many files one after the other did a quadratic number of
  reads: in a unit test with 8,000 files, 32 million before and 24,191 after, with 4.6 s instead of
  5.9 s of CPU time. Only helps when a repo is really fetched. Adapted: only the imports of the test
  differ.
- Expand param files in `aquery --include_param_files` only for the selected actions that use them
  (#34183, issue #34182). A `map_each` function that fails no longer aborts a query that filters out
  every action that uses its file. Needs the master commit for write errors above. Adapted: the base
  doesn't have #32115, so the param files keep its encoding.

## Fork patches

The fork's own commits. Those filed upstream stay as they are here until their PR merges; the PR
heads target master and can differ.

Filed upstream:

- Don't start a second worker for a repo while one that was evicted under memory pressure is still
  running (#33851, issue #33526). Both then wrote to the same directory.
- Drop stale remote metadata when an action rewrites an output locally after its spawn (#33662,
  issue #33660).
- Install base GC collects `<md5>.tmp.*` extractions that a killed client left behind (#33659,
  issue #33658).
- Release idle workers when an action's outputs can't be deleted (Windows) (#33730, issue #33729).
- Remote repo contents cache: don't open a repo file while it is moved into place (Windows)
  (#33664, issue #33663).
- Include path mapping in the key of the action that writes args to a file (#33657, issue
  #33656).
- Keep unmeasurable workers alive on Windows instead of taking them for dead (#33722, issue
  #33721). Complements #31724, which covers a missing `ps`. On windows-latest runners
  (TrapsterDK run 50640413797, 10 runs, 80 `java_library` targets), median wall time is 39.4 s on
  master and 34.6 s with this for a clean build, and 19.4 s and 14.0 s for an incremental one.
  With the PR's second commit and "Replace a stale sandboxed worker by a new one, not by an idle
  one", a sandboxed worker whose sandbox can't be cleaned for the next request, because it holds a
  file of an earlier request open (another JDK's `jrt-fs.jar`), is replaced by a newly created
  worker, at most once per request. An idle worker isn't used, since it often has the same file
  open. If the replaced worker was marked to be evicted because of memory pressure, so is the new
  one. Adapted: not if the replaced worker was also retired, which never shrinks the pool here.
  Without this, keeping workers alive exposes #33112 (every later request to that worker fails with
  PREPARE_FAILURE), which #33882 fixes upstream.
- Keep unchanged copies of inputs in the sandbox of a worker (Windows without symlinks) (#33113,
  written anew for the older sandbox code here). A copy that still has the size and digest of its
  input is neither deleted nor copied again, so a worker can hold it open. The digest of a copy is
  cached, so it is only read again after a change. Not in #33113 yet: a digest read in the clock
  tick of the last change isn't cached, since an edit in that tick would go unnoticed, and copied
  worker files are compared by digest. Size and modification time are only enough for a file that
  can't be read because the worker has it open exclusively, and (fork only) for a copied
  `lib/modules`.
- Copy each input of singleplex worker sandboxes only once (Windows without symlinks), into
  `bazel-workers/_inputs`, and hard link it into the sandboxes (#33892, issue #33891). Not in #33892
  yet: a copy is read again once its change time differs, so that an edit that keeps the size and
  modification time doesn't reach later requests. Creating or deleting a link changes that time too.
  Bazel checks the copy right before it does that and remembers the new time, so that its own links
  cause no reads if the modification time is in the past. An edit still goes unnoticed if it also
  sets the modification time back and comes after that check, but before Bazel has read the new
  change time or in the clock tick of that time. Windows only guarantees file times once the file is
  closed, so an edit that keeps the size may also go unnoticed while the tool still has it open for
  writing. So does one by a tool that restores the change time too, which Windows allows. After a
  worker has ended, each copy it had links to is read up to once more when it is needed again, even
  if no other worker uses it. If a copy that has to be read again is open exclusively, new sandboxes
  get their own copy, and size and modification time have to be enough for existing links until it
  is closed, so an edit that keeps both goes unnoticed until then. In rules_dx run 51327556892, two
  builds copied an estimated 55 GB into worker sandboxes, of 62 GB written to the disk, which was 0%
  idle at up to 287 MB/s while tools waited for it. They have 3.1 GB of different inputs, and 88% of
  the staged bytes are from external repos. The sandboxes have no links to the original files: a
  tool could change these, and nothing repairs the repo contents cache. A copy is only used if it
  has the digest of the input. If a request changes one, all actions that use it at that time fail,
  as in the hermetic Linux sandbox, and the next one gets a new copy. The copies are read-only, like
  outputs. Copies without a link are deleted after each command, and during one if they exceed 4
  GiB. An output that may be a hard link to an input is copied out of the sandbox. The links don't
  change the ChangeTime of the original files, unlike in dx6 (see below).
- Deduplicate path mapped spawns also when results don't reach the cache or there is no cache
  (#33652).
- Don't chmod another directory through a tree artifact's root symlink (#33655, fixes #33343).
- Say which path is missing when copying in place of a Windows symlink fails (#33739, issue
  #33737): the source, the link's parent directory, or a parent that is a file.
- Compact execution log: walk a directory on the thread that logs the spawn (#33755, issue
  #33754; #33738 had the wrong cause). The walks of all spawns shared one pool of one thread per
  CPU, and each waited for its tasks behind those of every walk submitted before it, so a spawn
  waited for every other spawn's walk: on a loaded Windows runner (rules_dx run 50688752777),
  `logSpawn` took 85 s at p50 and 400 s at most. Pool threads now only help the walking thread. In
  a GitHub-runner A/B with busy CPUs (devhusdk/bazel run 50774391353, 5 runs), the median total
  `logSpawn` time fell from 1006 s to 230 s and p90 from 3.04 s to 0.99 s on Linux, and the total
  from 73.0 s to 30.3 s on Windows, where p90 stayed at about 3 s. Replaces #33740 (lock-free entry
  hand-off), which measured no gain (devhusdk/bazel run 50706161956).
- Hold no zstd buffers in a compressed download between writes (#33750, issue #33749). Every
  in-flight compressed ByteStream read held a 128 KiB input buffer: 1.69 GB in 12,863 buffers in
  a rules_dx nested server. In a local A/B with 60,000 small cache hits, the largest heap after a
  GC fell from 6.5 GiB to 0.65 GiB. The decompressor also passes on no empty writes anymore, which a
  stream that has already computed its digest rejects.
- Check all directories that a repo listed in one batch (#33865), right after the other inputs. Each
  listing was one more request to the remote repo contents cache, made after the previous one, and
  restarted the lookup. A cache hit for a repo with 3,961 listings took 2.0 s instead of 10.5 s on a
  Windows runner with a local cache, and 2.2 s instead of 91.2 s on Linux with a 10 ms round trip
  (devhusdk/bazel run 51320105033).

- Don't hold a Skyframe thread while a repo waits for a download (#33853, issue #33852).
  At most 256 fetches wait without one.
- Log source directories from their metadata in the compact execution log (#33833), instead of
  reading and digesting all their files again on the thread of the first action that uses them. For
  that, Bazel now also keeps the digests of files that the remote repo contents cache has in memory.
  The digest of a source directory with such files changes once, so the actions that use it can run
  again.
- Handle a crash while the previous command is finished like any other crash (#33810). It escaped
  the command dispatcher.
- Resolve labels in platform `flags` against the platform's repository (#33818).
- Read a file of 1 MiB or more once to digest it, not once per symlink that leads to it (#33902).
- Always expose `Action.execution_info` to Starlark (#33950, issue #33949), not only with
  `--experimental_google_legacy_api`.
- Ignore the `Class-Path` of jars on the compile class path (#33915, issue #12968). With
  `-Xlint:path`, each missing file it names gave a warning, or an error with `-Werror`.
- Reset `--experimental_use_llvm_covmap` in the exec transition (#33919, issue #33918), so tools of
  targets that set it share the regular exec configuration.
- Document that `rdeps` loads the whole universe for every depth (#33904, issue #13190).
- Fix a hang of `MerkleTreeComputerTest` (#33732). Its new check needs one line of master's
  6fac96a2ba: a Merkle subtree without subtrees of its own is built on the thread that prepared it,
  so canceling it now interrupts it. Before, it ran to the end for nothing.
- Use the same Bash path in a nested Bazel on Windows (#33952, issue #33951). If `BAZEL_SH` isn't
  set, the client detected Bash with backslashes in its path and a client under `bazel run` read it
  with forward slashes, so each restarted the server of the other.
- Remote repo contents cache: keep the files that were downloaded for a repo if a later command
  looks the repo up again and gets the same contents (#33937, part of #32179). After
  `--nokeep_state_after_build`, every repo served from memory was looked up again and its directory
  deleted. On Windows, that fails if a process uses a file in it, and so did the fetch that followed
  (rules_dx run 50992966862: `java.dll (Permission denied)` in the JDK's repo). This also holds
  after an interrupted or failed prefetch and after a command without a cache. Files that were added
  to the directory, e.g. a `__pycache__`, are deleted, unless they are in use. #31607 is broader
  (server restarts, changed contents), but moves the directory away first; drop this once it lands.
- Let an interrupt end the wait for the remote cache's capabilities (#33822, issue #33856), also for
  the actions that wait for the request of another one. A cancelled build no longer prints "Remote
  Cache: java.lang.InterruptedException".
- Complete a remote cache download as soon as its blob has arrived in full and matches its digest,
  without waiting for the server to end the call (#33826, issue #33825). The call keeps running, but
  if another call finds no free connection permit, it is cancelled and its permit taken. If the end
  didn't arrive, a download waited for `--remote_grpc_download_idle_timeout` (60 s).
- Update copied runfiles when their contents change (Windows without `--windows_enable_symlinks`)
  (devhusdk/bazel#146, #33942, issue #33941). With `--nobuild_runfile_links`, a tree was trusted if
  its manifest, which only lists paths, hadn't changed. Copies are now compared with their targets
  by digest and only those that differ are replaced, after releasing idle workers that hold one
  open. #29566 instead copies the whole tree once per command, behind a flag that is off by default.
  A stamp file, which is deleted by such an update, makes the action behind `--build_runfile_links`
  run again after it. #33718 instead evaluates that action for every tree in every build, on all
  platforms.
- Rewinding an action waits for path mapped spawns that are copying its outputs and keeps later ones
  from reusing them (#33652). Before, such a copy could miss files that rewinding deleted meanwhile.
  With the patch for #33652 above, which keeps executions for reuse until the end of the build if
  later spawns can't read their results from a cache, a rewound action could also copy its own
  deleted outputs and succeed with an empty directory output.
- Finish the previous command's build event upload before a command opens its `--profile` (#33810).
  With `--bes_upload_mode=fully_async` or `nowait_for_upload_complete`, a second command with the
  same profile path emptied the file while it was being uploaded, so the upload failed or had 10
  bytes.
- `repository_ctx.watch` with several labels fetches their repos in parallel (#33813). The fetched
  repo records that they were requested together, so the marker file and the remote repo contents
  cache also check them in parallel. Before, both the fetch and those checks went through them one
  after the other, even if the remote cache had all of them. Unlike with a label passed as the only
  path, the repos aren't materialized, since a rule that watches a file in each of many repos rarely
  needs their other files. In a marker file, a `+` precedes each input requested together with the
  one before it; a Bazel without this patch fetches such a repo again. Keys of the remote repo
  contents cache leave out the `+`, so they don't change.
- Rename `--experimental_generate_llvm_lcov` to `--generate_llvm_lcov` (#33253, issue #33252), so
  that Starlark transitions can set it. The old name still works on the command line, in rc files
  and in `config_setting`, but transitions, also those of analysis tests, have to use the new one.
- Reset `--generate_llvm_lcov` in the exec transition (devhusdk/bazel#122, #33959, issue #33918), so
  tools of targets that set it share the regular exec configuration. Rule sets read it only for
  coverage, which is off for tools.
- Deflake `ByteStreamUploaderTest` (#33806): its fake servers sent an error before they had updated
  the state that the client's reaction to it is checked against.
- List the inputs of a path mapped action in its work request by their mapped paths, as its
  arguments and its sandbox have them (#33861, issue #33860). The request had
  `bazel-out/<config>/bin/...`, where a sandboxed worker has no file, so a worker that looks up the
  digest of a file that its arguments name found none. Without digests, rules_dx didn't copy hosted
  jars before opening them, and the next request failed with `(Permission denied)` on Windows
  (rules_dx run 51258178678).
- On Windows, hard link the `lib/modules` of the JDK that a worker runs from into its sandbox
  (devhusdk/bazel#130, #33887, issue #33886; deleting hard links: #33883). Path mapped Javac actions
  always run in a worker sandbox, and with `--windows_enable_symlinks` their JVM couldn't start from
  a JDK staged through symlinks (rules_dx run 50936305232): `Error occurred during initialization of
  VM / Unable to load ...\lib\modules`. Cause: on Windows Server 2025, `stat()` of the C runtime
  returns a size of 0 for the symlink to that file; on Server 2022 the same JVM starts. A probe
  (devhusdk/bazel run 50974519153) shows that a hard link or copy of this one file is enough.
  9.4.0-dx24 to dx51 hard linked all inputs for this, and dx6 to dx9 had nothing. All other files
  stay symlinks: a new link changes the ChangeTime of the source file, so the next build checks its
  contents again. On another drive or without a free hard link (NTFS allows 1024) the file is
  copied, with a warning in the server log.
  With `--nowindows_enable_symlinks` all staged files are copies, and Bazel failed to replace those
  that the worker has open: `(Permission denied)` for 1463 log lines of rules_dx run 50948408906. A
  worker's own files now stay in place while their contents are the same.
  A new worker skips IDs whose sandbox directory still exists. It would be one that an earlier
  server left and Windows didn't let Bazel delete (see below), and the first request would fail on
  it too.
  `DeleteFileW` on Server 2022 deletes no link to a file that a process has mapped, so a running JVM
  kept Bazel from deleting the sandboxes of all other workers with the same JDK (devhusdk/bazel run
  50988513591, `open hard link, windows-2022`). Bazel now tries again with POSIX semantics, as it
  already does for read-only files. Server 2025 doesn't need that.
  This covers every file that `DeleteFileW` may not delete, so on Server 2022 Bazel may now also
  delete a program that is still running; that wasn't tried. On Server 2025, `DeleteFileW` did that
  in the same run, for a `java.exe` with other links.
- Wait for all threads of the server to exit on Linux (#33946, issue #33945). `bazel shutdown`, a
  server restart and the next command took a server for gone once its main thread was a zombie,
  although other threads could still hold its memory, files and sockets (since 9bafb5c623, in rc4).
- Delete the worker sandboxes that an earlier server left in `<output base>/bazel-workers` (#33803,
  issue #33840). A server deletes them only when it destroys its workers, so those of a killed or
  crashed server stayed until `clean --expunge`, and each destroyed worker left an empty directory.
  The first build of a server now renames them, and one background task deletes them all. (With one
  task each, the queue was full after 256, and the build waited for the others.) A worker also
  deletes the parent of its working directory. One output base had 701 of them, 389 empty. If some
  can't be deleted, for example because Windows has a file in them open, one warning has their
  number and the first path.
- Leave the log out of the error of a worker that has none, because its process never started
  (#33805). The stack trace of the failed read stood there as if it were the log (8,344 times in 8
  runs of rules_dx, e.g. 50992966862). A log that can't be read gives one line.
- Write recorded inputs that this version can't parse back to the lockfile unchanged (#33924, issue
  #33905). Bazel crashed when it had to write such an entry again, with `MODULE.bazel.lock` already
  open for writing.
- Name the reason why a directory can't be created on Windows (#33804). `File.mkdir()` doesn't tell
  it, so a full disk was reported as `(Not a directory)` (9 runs of rules_dx, e.g. 50992966862).
  Only the second attempt, which follows a failed one, asks for the reason.
- `shutdown` no longer discards repos that came from the remote repo contents cache (#33807). It did
  so when it ran without `--remote_cache`, and scanned the whole Skyframe graph for that: 40 s on a
  macOS runner (rules_dx run 50029315858), 24 s at the median with 160,000 targets and little free
  memory (devhusdk/bazel run 51062102502). The client kills a server that takes more than 60 s to
  stop.
- Name the combined coverage reports in the build event protocol only if they were built (#33812,
  issue #33811). If a test can't be built, the merged report is missing or left over from an earlier
  build. Until now, Bazel tried to upload it anyway, with a "No such file or directory" warning or
  an old report.
- Don't use a closed handle when a process is terminated while Bazel cleans up after its exit
  (Windows) (#33835; error texts: #33931, issue #33912). The next look at the exit code failed with
  `WaitableProcess::Terminate: The handle is invalid`, and for a worker that crashed the server
  (rules_dx run 51010981884).
  Each thread now has its own error text for processes and their output streams. Before, the cleanup
  could clear the error of a failed write in another thread, which gave an `IOException` without a
  message.
- Paths with spaces and non-ASCII characters in the Windows launcher: read escaped manifest entries
  and find manifest entries whose key isn't ASCII (#33930, issue #33908), and write the classpath
  flagfile of `java_binary` in the code page that its `java.exe` reads it in (#33935, issue #33907):
  UTF-8 if the manifest of `java.exe` sets that, otherwise the ANSI code page. If that code page
  lacks a character of the classpath, the launcher stops with an error that names the path.
- Delete the outputs of a rewound action that fails or loses an input (#33926, issue #33909; dynamic
  execution: #33928, issue #33913). With `--keep_going` and the remote cache losing an output, an
  action rewound twice could fail the second time while another action, which had read the output's
  metadata before that, used the partial file. Its wrong result was then cached under the digest of
  the complete input. Now it downloads the missing file again or reports it as lost, also if a
  symlink output leads to it. Before the deletion, the action's uploads and, with dynamic execution,
  the other attempt have to end, so nothing stores a half-deleted directory or writes a file after
  it.
- Download files in subdirectories of a directory output again after rewinding deleted it (#33927,
  issue #33910). This failed with "No such file or directory", since only the top directory was
  created again.
- Restore outputs declared with `ctx.actions.declare_symlink` as links on Windows when symlinks are
  emulated, instead of copying a target that is an existing file, which failed the action with
  "declared output ... is not a symlink" (#33940, issue #33939). When a path mapped action reuses
  the outputs of an identical one, its links are created at their final path, as Windows resolves a
  relative target when the link is created. Stacked on #33613.
- Write the `test.xml` of a test that didn't write one in the Bazel server, not with a spawn
  (#33960, issue #33841; removal of the old tools: #33962, issue #33961). The spawn was cached and
  scheduled apart from its test: it asked for the test's resources a second time, and a build that
  ended while it waited left a cached test without its `test.xml`. In one rules_dx Windows job 3,412
  of 4,655 such spawns ran, 1,514 of them for a cached test. The file has the test status and marks
  timeouts like the one that rc5's spawn writes (#32951). A `test.xml` that couldn't be written
  completely is deleted. The tools `generate-xml.sh` and `xml.exe`, which nothing runs anymore, are
  gone from `@bazel_tools`.
- Name the flags to change if a path mapped spawn has no strategy. The error blamed the strategy
  flags and didn't name `--experimental_output_paths=strip`. It now says which kinds of
  strategy can run the spawn, and names the flag that turns off path mapping for just its mnemonic,
  `--modify_execution_info=<mnemonic>=-supports-path-mapping`, instead of for the whole build
  (#33917). The strategy flags needn't be at fault: with the default strategies, a `no-sandbox`
  spawn also fails unless a worker or remote execution can run it.
- Tell Starlark transitions apart by the order of the dicts they read, and by the package they are
  defined in (devhusdk/bazel#149, #33794, issue #33793). Two transitions with equal dicts in another
  order, or with the same function and setting strings in two modules, could get each other's cached
  result: flags in the wrong order, or the setting of the other module.
- Download the `MODULE.bazel` file of a module with patches once instead of three times (#33824,
  issue #33823). The patch files were only requested after the download, and each of the two
  Skyframe restarts that followed downloaded the file again. In rules_dx, which patches 36 modules,
  that was 72 of 543 downloads of a cold module resolution.
- Build the `default` output group with `bazel test --output_groups=x` only for the targets whose
  tests run (#33815, issue #33814). Bazel added it for every target and aspect of the command, so
  one `bazel test` couldn't both run the tests and build only group `x` of the other targets.
- Limit glibc's malloc arenas of the server on Linux (#33944, issue #33943): the client sets
  `MALLOC_ARENA_MAX` for it unless the user has set that or `glibc.malloc.arena_max` in
  `GLIBC_TUNABLES`. Without a limit there are up to 8 arenas per CPU, and each keeps freed memory.
  Actions, repository rules and `bazel run` don't see the variable, and batch mode doesn't set it.
- Start the server with an AOT cache (JEP 483, 514 and 515) in the Linux binaries (#33893, issue
  #33881): the release job trains one server on the CI build of a pinned rules_dx commit and packs
  the cache into the binary (`//src:server_aot_cache`). The JVM only takes it with the JDK, the
  server jar and the mtime of that jar it was trained with, so the client gives the jar a fixed
  mtime, and starts without the cache when it doesn't fit. On a CPU with other features the JVM
  drops the machine code in the cache and uses the rest. The client leaves the cache out for another
  `--server_javabase`, an `--extra_classpath` and JVM options that can't be combined with it. A
  cache trained on Bazel's own source tree gained almost nothing. In a warm rules_dx CI job on
  another runner (4 CPUs, 4 interleaved runs), the median of setup and build is 267 s without and
  232 s with the cache on x86_64, and 258 s and 222 s on arm64. The binary grows from 67 to 119 MB
  and from 65 to 116 MB (rules_dx runs 51344488914 and 51312932150).
- Delete what an interrupted garbage collection of the repo contents cache left in the trash before
  looking at the entries (#33896, issue #33895). Without it, a server that is never idle for long
  enough to finish a run moves entries to the trash without freeing disk space. Goes on top of
  `--repo_contents_cache_gc_max_size`.
- `--repo_contents_cache_gc_min_free_space` (#33899, issue #33898): when a command ends and the disk
  of the repo contents cache has less free space, delete the least recently used entries that no
  running command uses, without waiting for the idle delay. The other limits don't look at the disk:
  many busy servers can fill it before one of them is idle for long enough, and a size limit doesn't
  know what else takes up space. Goes on top of `--repo_contents_cache_gc_max_size` and the patch
  that only marks entries as used in commands that analyze. Replaces the flag of the same name on
  9.4.0-dxN, which read the free space again after each entry and so could empty the cache on file
  systems that free space late.
- Keep the entries that repos of the running server link under `--repo_contents_cache_gc_max_size`
  and `--repo_contents_cache_gc_min_free_space`, also between commands, and warn when that keeps the
  cache over its size limit. Deleting them left dangling links, and a workspace that needs more than
  the limit fetched them again after every command. The entries of repos that no module and no module
  extension defines anymore, such as the old version of a dependency, are released after each
  command. The check for free disk space doesn't measure entries that are leased when it starts. The
  size limit and its warning are in #33173, the rest in #33899.
- Read the links in the external directory of the output base when the first command of a server
  starts, and keep what they link in the checks for `--repo_contents_cache_gc_min_free_space` and
  `--repo_contents_cache_gc_max_size`, until a repo is fetched again or found to be undefined. A new
  server didn't know what its repos link, so on a short disk its first fetch, or the check after a
  `bazel info`, deleted these entries and all their repos were fetched again. A kept entry doesn't
  count as used, so the age limit still deletes it. With `--batch`, links of repos that are no
  longer defined keep their entries too. Part of #33899.
- Release the repo contents cache entry of a repo that no longer exists also when a command requests
  that repo, such as `@@+ext+foo-1.0`. The server took the failed lookup for a repo that is set up
  and kept the entry until it exited. Part of #33899.
- Keep the repo contents cache entries of a `bazel run` command until its program has exited. The
  client takes over the lock of the command's lease and the program inherits it, so garbage
  collection no longer has to guess from the last use of an entry how long a program needs it. A
  Bazel server that the program starts doesn't inherit the lock: `BAZEL_RUN_LOCKS` tells its client
  which file descriptors to close, and a program that starts Bazel without it keeps the lock. Not
  covered: programs that close inherited files, and programs started by a `--script_path` script or
  directly from `bazel-bin`. Part of the leases of #33172.
- Limit the size of the repo contents cache at the end of a command that added an entry too, and
  count the entries that older Bazel versions keep in the previous layout. If entries in use keep
  the cache over the limit, each later command of the server tries again. Servers that run one
  command after the other or are shut down after each task never reach the idle delay, and an
  upstream release that shares the cache adds entries that only the age limit deleted. A command
  with `--nofetch` that uses such an entry now holds the lock of the previous layout, so that no
  other server deletes it meanwhile. That lock is in #33172, the rest in #33173.
- Run the idle tasks of a command that fails between the setup of the modules and its own start,
  unless its options failed to parse (#33929, issue #33911). On a full disk, no command can write
  its lease in the repo contents cache or fetch the repo of a Starlark flag, so without it the free
  space limit above never runs. Needs none of the patches above.
- Restart persistent workers when a repo links to another directory than before, because its entry
  in the repo contents cache was deleted or `bazel fetch --force` added a new one (#33948, issue
  #33947). Active workers, multiplex ones too, are replaced once they are returned. The key of
  a worker has no real paths, so a worker whose JDK was fetched again kept running from the old
  directory, also after garbage collection deleted it. Needs none of the patches above.
- Retire also the workers that a command borrows at the moment the contents of a repo move. The pool
  missed them, so they were used again later although their old files can be deleted. A multiplex
  worker that joins a process while it is retired is replaced too, and doesn't shrink the pool. Part
  of #33948.
- Repo contents cache GC: the limits on the size and the free space first delete the entries that
  only commands without analysis, such as queries, ever used, and then the least recently used ones.
  One query over `deps(//...)` fetches the toolchains of every host, which this machine doesn't
  build with. Up to dx11 they were deleted after a day without use. Without either limit they now
  stay until `--repo_contents_cache_gc_max_age`. Goes on top of the free space limit above. `fetch`
  and `vendor` also count as a use of the repos they ask for (from #33897, which has a simpler
  version of this patch).
- Use the repo contents cache entry that another server added while this one fetched the same repo
  (branch `dx10-reuse-concurrent-fetch`) (#33894). Before, both servers kept their copy until
  garbage collection deleted one: rules_dx had an entry of 3.8 GB twice, added 19 s apart.
- Don't crash the server after a disk cache garbage collection when the deletion rate in its log
  message overflows (#33850, issue #33849): at 2 to 4 GiB/s, or within less than a millisecond. The
  time left out full minutes, so slow ones crashed too: 1 GiB in 60.4 s counted as 2.5 GiB/s, and
  exactly 60 s divided by zero.
- Run a test tagged `no-coverage` without coverage collection when coverage is enabled (#33885,
  issue #33884). Its action gets no coverage inputs, outputs or environment and has the same key as
  without `--collect_code_coverage`, so one `bazel test --collect_code_coverage` can run all tests
  and share the results of tagged ones, unless they use binaries that are built differently for
  coverage. Before, the tag had no meaning to Bazel, and skipping such tests with
  `--test_tag_filters` took a second command to run them. If no test and no baseline has coverage,
  the missing report is now a warning instead of an error. `java_test` still runs a tagged test with
  its coverage runner.
- Keep the output of actions when `--ui_event_filters` hides the events that carry it, with
  `--ui_keep_action_output` (off by default) (#33955, issue #33954). `--ui_event_filters=-info`
  hides Bazel's own INFO messages, but also compiler warnings and the test logs of
  `--test_output=errors` and `all`.
- Report in the build event protocol why a new server was started (`BuildStarted.server_start`) and
  why the analysis cache was discarded (`BuildMetrics.analysis_cache_discard`), with the names of
  the options that changed, but not their values, which may contain secrets (#33964, issue #33963).
  Before, only the warnings in the terminal said this.
- Add the subject (package, target or toolchain type) and the location in the BUILD file to
  `FailureDetail`, for missing packages, targets and toolchains and for targets whose analysis fails
  (#33958, issue #33957). A toolchain error in a dependency now keeps its own code instead of a
  generic one. The command still exits with 1; on master, it exits with 36 if the cause is an I/O
  error.
- Report packages that can't be loaded, or are loaded with errors, in the build event protocol
  (#33966): an `Aborted` event with the new id `package`, for each such package with `--keep_going`,
  otherwise for at least the first. `bazel query --keep_going` only named these packages in the text
  of its error messages. Repos that can't be fetched already have such an event.
- Say why an incompatible target was skipped (#33986): the description of its `SKIPPED` event in the
  build event protocol names the dependency chain and the constraint that the target platform lacks,
  as the error for an explicitly requested target does.
- Explain in the JSON profile why a repo is fetched and why it isn't added to a repo contents cache
  (#33988). `jq -r '.traceEvents[] | select(.cat == "Fetching repository" and .ph == "i") | .name'`
  lists the reasons. Changed environment variables are named without their values, also in the
  warnings about outdated vendored and remotely cached repos.
  The symlink that makes a repo uncacheable is named with the target it had before replanting, since
  replanting can replace it with a copy of its target on Windows. Up to dx13, the fetch failed then.
- Let the background process of `clean --async` delete the sandbox trash when the server shuts down
  (#33999). The server waited until all of it was deleted, and the client killed the server after 60
  seconds. The server still waits on Windows, or if that process can't be started.
- Free the Skyframe thread while a repo rule or module extension runs a program with `execute`
  (#33995, issue #33994, stacked on #33851 above). Each fetch held one of the
  `--loading_phase_threads` until the program ended, so with as many programs as threads nothing
  else could be loaded. The program now runs in the background and the thread does other work until
  it is done. Each evaluation pool has as many permits as threads, not counting the spare threads of
  #33285 above, and a program needs one, so no more programs run at once than before. The spare
  threads stay for work that still holds its thread, such as extraction.
- Restore inputs and directory permissions in a reused sandbox (#33997, issue #33996). Bazel only
  looked for changes in the names of directory entries, so the next action could read a wrong input
  if an earlier one replaced an input symlink, moved an input directory or wrote to an empty input,
  and could fail if it changed the permissions of a directory. A test that deleted its runfiles
  directory left the rest of its sandbox to the next test. Without in-memory contents
  (`--noexperimental_inmemory_sandbox_stashes`), the runfiles directory was moved before the
  cleanup, so a symlink of the earlier test could take it out of the sandbox. The modification times
  and extended attributes of directories are still kept. Adapted: copies of inputs (Windows without
  symlinks) are compared with the input, as before, not by change time, which other workers with the
  same hard link update.
- Don't empty a source file when reusing a sandbox (also #33997, issue #26615). Without in-memory
  contents (`--noexperimental_inmemory_sandbox_stashes`, and sandboxed multiplex workers), creating
  an empty input such as an implicit `__init__.py` emptied the target of a symlink that an earlier
  action had left in its place.
- Only read the directories of a worker's sandbox that changed since its last request (#34179 and
  #34180, issue #34178, on top of #33997 above). Every request read each input symlink again. The
  in-memory contents are now used by all sandboxed singleplex workers.
  `--experimental_worker_sandbox_inmemory_tracking` now takes `[mnemonic=]value`, so `=false` turns
  them off, and a mnemonic alone is an error. Changes that the worker process makes while its
  sandbox is prepared, or after the clock was set back, are now found at the next request, copies of
  the targets of input symlinks are made again, and a directory that two inputs spell differently on
  a case-insensitive file system is read in full.
- Collect garbage in the repository cache at the end of a command too if the server has stored an
  entry since it last started to, and delete leftover trash after any other command (#33989).
  Servers that run one command after the other never reach the idle delay, so the limits weren't
  applied and what a killed server left in the trash stayed. The next command interrupts it, and it
  is due again after that command. A busy server that stores nothing still doesn't collect what a
  server without limits stored, or what a lowered limit no longer allows, before it is idle. Goes on
  top of #33000 above. Unlike the patch on 9.4.0-dxN, `shutdown` doesn't wait for it, so
  `build && shutdown` may end it before it deletes anything.
- Read the responses of singleplex workers in a thread per worker that blocks, as for multiplex
  workers, instead of checking every 10 ms (#33984), so that a response is no longer noticed up to
  10 ms late. On Linux, 1,000 actions on 4 workers took (median of 7 runs, before and after, on
  master) 2.63 and 0.14 s if each needs about 0.1 ms, 2.60 and 1.05 s for 1 to 8 ms, and 8.14 and
  6.98 s for 12 to 50 ms. Each worker costs the server one more thread and two more file
  descriptors. On Unix, the read also ends when the worker has exited but a child of it still has
  its output open. A worker's process that can't be added to its cgroup is now killed instead of
  left running.
- Report targets that don't exist, but that another target refers to, in the build event protocol
  (#33993): an `Aborted` event with the existing id `unconfigured_label`, the reason
  `LOADING_FAILURE` and the error message. `query` had no event, and `cquery` and `build` had at
  most one without a message. For `cquery` and `build`, this includes `select()` conditions,
  aspects, toolchains, platforms and their `flags`, and the build settings of transitions. The event
  names the missing target, not the one that refers to it. A query can also report labels outside
  its result, and `labels()` has no event.
- Let only the request fail whose worker fails to start (#34002, issue #34001). Its resources and
  its place in the worker pool stayed in use, so with `--keep_going` the other actions had to do
  without them. If the request was waiting in the queue, the action that had just released its
  resources got the error, and the others in the queue could wait forever.
- Don't discard a worker that started and finished its first action while Bazel collected the worker
  metrics (#34127, issue #34126). It was missing from the measurement, so Bazel took it for dead
  (`KILLED_UNKNOWN`) and killed it the next time it was returned or borrowed.
- On macOS and the BSDs, check whether the server itself still runs, not its process group (#34009,
  issue #34008). Processes that the server started, such as a daemon of a workspace status command,
  stay in that group, so the client waited 60 seconds for a server that was gone. After a crash, the
  next client still kills them, but doesn't wait for them.
- Keep the exit code of external dependency errors in `mod`, `fetch` and `vendor` (#34007, issue
  #34006). With `--lockfile_mode=error` and an outdated lockfile entry of a module extension, they
  exited with 2, not 48 as `build` does, and `mod` exited with 37 if the hash of a registry file was
  missing or a registry couldn't be reached. Adapted: the tests also run `mod tidy --diff`.
- Apply the entries of a git-style patch that have no chunk (#34052, issue #34051): deletions of
  empty files and those written by `git diff --irreversible-delete`, which were skipped, and added
  empty files, which failed. Also handles spaces and git's quoting in the paths of all entries.
- Fail on binary changes and copies in a git-style patch, which aren't supported, instead of
  skipping them (#34054, issue #34053). Goes on top of #34052.
- Don't copy an input while another action's prefetch puts it in place (Windows without
  `--windows_enable_symlinks`) (#34158, issue #34157). A symlink action, a prefetch of a symlink, or
  a spawn with a symlink output copies the target without waiting for other prefetches, and failed
  with "being used by another process" if the target was just being moved into place or copied. Goes
  on top of #33664. On a windows-2022 runner (TrapsterDK run 52597903769, upstream version), a build
  made for this failed 10 of 10 times without the patch and 0 of 10 with it.
- Put the failure detail on the `aborted` events of packages, missing targets, target patterns and
  targets that couldn't be analyzed (bazelbuild/bazel#34154, bazelbuild/bazel#34161 and
  bazelbuild/bazel#34162). With `--keep_going`, each failure now has its own code, subject and
  location; before, only `finished` had one, for the whole build. Each root cause also has an event
  with its own detail. A target doesn't repeat the message if the event of the root cause has it,
  unless another of its errors differs only in the message. The detail of a package with errors also
  has the location now. Goes on top of bazelbuild/bazel#33958, bazelbuild/bazel#33966 and
  bazelbuild/bazel#33993.
- Shut down the channel to a remote cache or executor (#34074, issue #34073) when a command ends
  before the server has sent its capabilities, and when they can't be fetched. Until then, each such
  command left a channel behind, and gRPC logged "Previous channel ... was garbage collected without
  being shut down".
- Let waiting build actions go before waiting tests (#34076, issue #34075): local tests that wait
  for resources only get what the waiting build actions leave. In CI builds, two or three long tests
  held the CPUs while 223 to 901 other actions waited.
- Kill a worker process that hasn't ended 10 seconds after SIGTERM (#34078, issue #34077). Bazel
  waited for it without a limit while it held the lock of the local resources, so no local action
  could start, and an interrupt didn't end the build. This may be the cause of a CI build that hung
  for an hour with 48 actions scheduled and none running, but that build left no thread dump.
- Avoid "Text file busy" errors (ETXTBSY) when a file that Bazel has just written is executed while
  Bazel starts another process. A worker request waits for a process start that may still hold the
  file open (#34068, issue #34067), `ps` for the worker metrics starts through the same factory as
  all other processes (#34070, issue #34069), and a download completes only after its file has been
  closed (#34072, issue #34071).
- Match the alternatives in regex options such as `--remote_download_regex` without the regex engine
  (#34081, issue #34080). Each output is matched against that flag, which took 2.3% to 2.6% of the
  server's CPU time in a build with 22,973 remote cache hits. Now it takes 0.09%.
- Don't run the coverage post-processing spawn of a test that has neither a merger nor an LLVM
  collector (#34114, issue #34113). It only created an empty `coverage.dat`, which Bazel now does
  itself. In one coverage run of rules_dx, that was 4,423 of 129,293 spawns.
- Rerun a test with coverage when `--experimental_split_coverage_postprocessing` changes (#34119).
  The flag was missing from the action key, so results from before the change were reused.
- Put the failure detail on every `finished` event of the build event protocol (#34137, issue
  #34136). Only `build` had it: `test`, `run`, `query` and `fetch` only sent the exit code, and a
  command that failed before it started, for example on a bad option or an unknown module, sent no
  `finished` event. Adapted: an early exit still runs the idle tasks (#33929), and its `started`
  event still says why the server was started (#33964).
- Report a missing module with the failure code `MODULE_NOT_FOUND` instead of `BAD_MODULE` (#34135,
  issue #34134). The error that shows the dependency chain replaced the code. The exit code stays
  48.
- Look for tasks to steal in the thread pool of `--experimental_async_execution` only if it has
  queued tasks (#34177, issue #34176). Each of its 5,000 workers looked at all other queues before it
  went idle. For a build of one action on a GitHub runner, that is 1.6 s instead of 5.2 s of server
  CPU time and 0.9 s instead of 1.8 s of wall time (medians of 12 pairs, on master); a large build
  saves about as much, which doesn't show there. #33687 fixes the order of the same scan and will
  conflict in a small way.
- Don't crash the server after analyzing a chain of about 2,000 or more dependencies (#34185, issue
  #34184). The collector that runs after analysis waited for the dependencies of each target on the
  same stack, which ended in a `StackOverflowError`. Now its tasks don't wait for each other.

Not filed yet:

- With a local repo contents cache, add each repo that the remote repo contents cache injected, and
  whose files are all on disk, to the local cache when the command precompletes. The repo is hard
  linked into the new entry, so other output bases use it instead of downloading and keeping their
  own copy. Only files that belong to the repo and are unchanged are linked. A repo that commands
  read in part isn't added, since completing it would add downloads. That includes most repos whose
  files only actions read: Bazel reads `BUILD` files from memory.
- `--repo_contents_cache_gc_min_free_space` doesn't count files of an entry that are hard linked
  elsewhere too as freed, and keeps entries whose deletion would free nothing. Windows has no link
  counts, so there they still count in full.
- Keep `--repo_contents_cache_gc_min_free_space` while a command runs, and on the disk of the
  download cache too, which can be another one and is also checked if the repo contents cache is
  disabled. The check runs before each fetch, before and after each download and when a command adds
  a repo to the repo contents cache. It deletes the least recently used files of
  `--repository_cache` before any repo, and doesn't count those that are hard linked elsewhere as
  freed. Space that a check freed and the file system doesn't report yet counts for the later checks
  of the command, unless the free space grew during the check. Only one server at a time frees
  space, and a download cache whose check fails is tried once per command. With
  `--repository_disable_download` the download cache is not checked. Fetching large repos could fill
  a disk within one command. The check of the repo contents cache during commands is in #33899. The
  part for the download cache isn't filed; it needs the garbage collection of #33000.
- Write strings to the build event protocol as Unicode: labels (also of alias targets, aspects and
  test suites), target patterns, packages, tags, output groups, primary outputs, output URIs and
  command lines. Non-ASCII names were encoded twice. The open #32111 covers the same fields; drop
  this patch when the base has it, or strings are converted twice.
- With Skymeld, plant the symlinks for lazily loaded packages once per external repository (branch
  `skymeld-noop-targets`). Every build submitted a task for each package to a pool of up to 200
  threads and waited for it, though most tasks had nothing to do. Threads now only start if a target
  needs symlinks to several new repositories. Adapted: the base has no reserved directories in the
  execroot, so the message for a conflicting symlink stays in `IncrementalPackageRoots`.
- Load the packages of `deps(X, N)` with N below 20 in parallel (#34187, issue #34186). They were
  loaded one at a time, since the preloading knows no depth. Packages that are missing at the same
  time are now loaded together, with as many threads as a single package uses, and none past the
  depth. On master, on a hosted Linux runner with 4 CPUs, `deps(X, 10)` for the `BazelServer` target
  of the Bazel repository took 5.4 s instead of 8.8 s on a fresh server, with 20.0 s instead of
  28.9 s of server CPU, and 15.3 s instead of 20.1 s with a fresh output base (medians of 10 runs
  each). Queries whose packages are already loaded don't get faster. Not measured with this base.
- End idle workers when a local action without a worker declares more memory than the machine has
  available (Linux only, #34191, issue #34190, on top of #34078 above). Just enough of them are
  ended, at the same time, or none if all together wouldn't cover it, and the action waits until
  they have exited. Idle workers aren't part of the
  memory budget, so such an action could start and use up the memory of the machine. Adapted to
  #33948: ending a retired multiplex worker doesn't block the creation of others either, and no new
  worker joins a process that is being ended. On hosted 16 GB runners without swap, with 7 GB of
  idle workers and an action that needs 8 GB, master finished 0 of 4 builds and the change 4 of 4.
  Ordinary Java builds showed no gain: their medians were 1.2% and 1.3% higher, with too few builds
  to say why. Measured on master with an earlier version that ended the workers one after another,
  not with this base.
- Compress build events of at least 32 KB with zstd while they wait for the acknowledgement of the
  Build Event Service (#34192). Some services acknowledge only at the end, so Bazel kept all sent events in
  memory: in one CI build, 509,717 events took 1,216 MB, a third of the live heap. A resend sends
  the same bytes, and without zstd the events stay uncompressed. Related: issue #20579. Adapted: the
  base already keeps bytes instead of messages, so only the compression is new. Not measured with
  this base.
- Remember finished downloads by the exec path that the input already holds, not by a new absolute
  path (#34197). In one CI build these entries, with those of finished uploads, held 122 MB. For 200,000
  files on master, each kept 24 bytes instead of 288, and a symlink with its target 208 instead of
  328. Files outside the exec root still have an absolute path. Not measured with this base.

Kept until the base has the upstream fix, which needs master code that the base lacks:

- Fetch a repo again when the remote cache has lost its files: commands end with the exit code for
  lost remote files, so the retry fetches the repo again. This covers reading a file and
  materializing a repo for `ctx.path`. Upstream: #31452 (#30218), or #30451. Both conflict with
  the base's remote repo contents cache overlay, which master has since rewritten. Replace this with
  #31452 once the base has that rewrite.
- When that retry looks up the repo again, don't use an entry whose files the remote cache has lost.
  A cache that doesn't check action results still serves it, so every retry failed with exit code 39
  and the repo was never fetched. The server remembers the digest of the repo's `Tree` until a fetch
  has uploaded the files again; without uploads, it fetches the repo until it exits. #30451 has the
  same check, by repo name. Unlike #33001, this adds no request to a cache hit. Drop it together with
  the patch above.

Dropped in dx6, with what replaces them:

- Resolve symlinks into in-memory repos when reading external repos: replaced by #31497 (above).
  Its tests `testGlobThroughSymlinkFromUpToDateRepoIntoInMemoryRepo` and
  `prefetchFiles_nativeRepoSymlinkIntoInMemoryRepo_materializesTarget` pass with #31497.
- Keep interrupts as interrupts while building shared Merkle subtrees: covered by #30516
  (TaskDeduplicator), which rc4 has.
- Bound every remote repo contents cache call by `--remote_timeout`: covered by the gRPC deadline
  of #29912, which rc4 has.
- Key the caches on whether Windows symlinks are emulated with copies: dropped. Caches key inputs
  by contents, not by how they are staged (sandboxed and local spawns on Linux share keys too),
  cache hits recreate symlinks in the reader's own mode, and no failure was seen.
- Hard links for all inputs of a Windows worker sandbox (TrapsterDK run 50638889985): peak disk
  2140 MB to 277 MB, but no faster (55.0 s and 54.0 s clean, 40.9 s and 40.4 s incremental), and a
  no-op build rose from 0.23-0.68 s to 0.57-1.09 s because 164 actions recheck inputs whose
  ChangeTime the links change. It was also what let the JVM of a path mapped Javac worker start,
  which this list missed; a hard link for `lib/modules` (above) replaces it. Back in dx12 for
  Windows without symlinks only, with links to a copy of each input (above): a larger build copies
  tens of GB.

## Dropped on 10.0

Dropped after dx17:

- Local resource reservation, `--experimental_prevent_local_action_starvation`
  (bazelbuild/bazel#33858, closed): large actions started earlier, but builds got no faster. On
  GitHub's Linux runners with 4 cores (10 pairs of runs, 100 small actions next to large ones), the
  median wall time was 25.7 s without and 25.2 s with it for 7 large actions, and 26.1 s both ways
  for one that 24 others wait for.

Dropped after dx15:

- Load all Starlark flags of a command together, so that flags in different repos share one fetch
  round: bazelbuild/bazel#33354 from another author does the same. It doesn't apply cleanly to the
  base, so until the base has it, each flag waits for its own fetches again. On GitHub runners
  (devhusdk/bazel run 50688957536, 7 interleaved runs, 6 rule sets, `build --nobuild`), cold median
  wall time was 19.8 s on master, 16.0 s with the patch and 16.2 s with #33354 on Windows, and
  8.55 s, 7.41 s and 7.39 s on Linux.

Carried on 9.4.0-dxN, not here:

- Already in the base: the Windows `sh_binary` launcher bash fix, the JSON worker output parse
  fix, the idle server ping fix, MSVC params file quoting (#31570), and the earlier master
  cherry-picks that it contains.
- Closed upstream: reuse of Merkle subtrees with equal contents (#33409). In-flight subtrees keyed
  by exec path (#33408): the base does it for uploads. Lockfile write invalidation (#33136): the
  hidden lockfile is no longer in Skyframe (#33334, above); a write to `MODULE.bazel.lock` still
  invalidates.
- Covered by other patches here:
  - remote repo contents cache hits with lost files as misses (#33001): the repo is fetched again;
  - skipping only the repository cache entries in use (#33323): part of #33000;
  - removal of empty repo contents cache hash directories (#33310) and holding entry locks only
    during commands: the leases of #33172;
  - shared copies for the hard links of Windows worker sandboxes: `bazel-workers/_inputs`.
- Project-specific flags and policies: `--rules_dx_requires_patched_bazel`,
  `--experimental_analyze_toolchain_declarations_once` (the fork's gate for #31301),
  `--experimental_static_exec_baseline` (#33184), `--shell_executable_target` (#33403), user
  transitions on `--experimental_use_llvm_covmap` and `--experimental_strict_java_deps`,
  `--experimental_exclude_xcode_from_exec_config`, `--repo_contents_cache_gc_keep_recent` (the size
  limit here also deletes recently used entries), the low-local-priority queue, the remote cache
  recheck after a long wait, refusing cached downloads, the disk cache write limit, the remote repo
  contents cache request and upload limits, reuse of remote repo contents cache hits in memory
  without another lookup once Skyframe dropped its state, and their storage in the local repo
  contents cache and disk cache, hardlink-sandbox execroot reuse, and concurrent `xcode_configure`
  queries (moved to apple_support#722).
