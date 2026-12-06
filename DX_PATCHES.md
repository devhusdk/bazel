Patched Bazel 9.4.0 for rules_dx. Bazelisk: put `devhusdk/<tag>` in `.bazelversion`.

The build label of release `9.4.0-dxN` is `9.4.0-dxN`. Bazel's `bazel_compatibility` check treats
it as release 9.4.0. (9.4.0-dx1 shipped with the bare label `9.4.0`.)

Base: the upstream `release-9.4.0` branch.

On top:

- Remote repo contents cache: reproduce directory symlinks and symlink loops when prefetching
  into external repos, keep files in place while prefetching, only cache repos whose symlinks
  can be reproduced, don't cache repos whose root is a symlink (bazelbuild/bazel#31442,
  #31443, #31444, #31446, #31452).
- Treat remote repo contents cache hits with lost files as misses, fixes "Missing digest"
  (#30218, #33001).
- Create the parent directory of a prefetched output symlink (#32451, #33003, #33004).
- Materialize buildozer before running it in `bazel mod tidy` (#32997, #32998).
- Avoid false-positive normalization in `OsPathPolicy.needsToNormalize` (#32601, #32931).
- Garbage collection for the repository cache (#33000); lookups and stores no longer recreate or
  age entries.
- Garbage collection of the repo contents cache deletes entries no live server uses, instead of
  taking a global lock that every server holds while it runs (#33172), and
  `--repo_contents_cache_gc_max_size` bounds the cache size, deleting the least recently used
  entries first (#33173). Entries of the old layout are collected as well.
- Windows: skip the WSL `bash.exe` when `BAZEL_SH` is unset (#32508, #32509).
- Keep CRLF line endings when patching (#32510, #32511).
- Windows Java launcher sets `JACOCO_MAIN_CLASS` (#32479, #32480).
- `proguard_allowlister` in C++, accepts leading whitespace (#32999).
- `@bazel_tools//tools/jdk:proguard_allowlister` uses the prebuilt binaries of java_tools v23.0
  where they exist, so Java-only builds don't need a C++ toolchain for the execution platform
  (#32316, #32318). Remove once the bundled rules_java selects the prebuilt itself.
- Recreate directories of empty tree artifacts on action cache hits (#32474).
- `--rules_dx_requires_patched_bazel`: a no-op common option. rules_dx's rc files set it, so a
  Bazel without these patches fails fast with an unknown-option error.
- Windows client: `MakeDirectories` tolerates another client creating the same directory at the
  same time, like the POSIX client does (fixes `MakeDirectories(c:\bz) failed: (error: 183)`).
- Repo rules and module extensions retry deleting their working directory (Windows locks).
- Windows: fix params file quoting for MSVC (#31570); don't hang on compilation actions.
- Run without the repo contents cache if its lock can't be acquired; stop using the remote repo
  contents cache once the remote cache is unreachable; treat local repo contents cache entries
  without contents as misses.
- Don't crash when rewinding is asked to recover a lost repo file; guard symlink action targets
  against rewinding (#32517).
- Propagate analysis failures of toolchains with `--allow_analysis_failures`.
- Use the actual target's key when an aspect follows an alias.
- Remote downloader: check the blob digest before reading it, and use its own circuit breaker.
- Retry replacing `server_info.rawproto` when access is denied.
- Skip gcov in `collect_cc_coverage.sh` when there are no `.gcda` files.
- Don't request discovered scheduling dependencies individually.
- Don't reopen a `LazyFileOutputStream` after close (leaked handles of stale downloads).
- Windows worker sandbox: keep unchanged input and worker-file copies (checked by digest)
  instead of deleting and copying them again for every request.
- Only fetch `@local_config_winsdk` when a resource compiler is needed (#33062).
- Bazel's own writes to `MODULE.bazel.lock` and the hidden lockfile no longer mark module
  extensions and their dependents dirty on the next command (#33135). With
  `--lockfile_mode=refresh`, registries are still refetched when such a write changes the
  registry file hashes or selected yanked versions.
- Toolchain resolution (one line per upstream PR, with the flag that enables it):
  - https://github.com/bazelbuild/bazel/pull/31046: one registered toolchains value per
    requested toolchain type, skipping native declarations of other types. No flag.
  - https://github.com/bazelbuild/bazel/pull/31309: propagate analysis phase flags to the
    no-config configuration. No flag.
  - https://github.com/bazelbuild/bazel/pull/31592: expand registered toolchains once per
    `--extra_toolchains` instead of per configuration. No flag.
  - https://github.com/bazelbuild/bazel/pull/31301: evaluate `target_settings` during toolchain
    resolution (no flag; `target_settings` is no longer a dependency of `toolchain`) and analyze
    configuration-independent toolchain declarations once, behind
    `--experimental_analyze_toolchain_declarations_once` (default off).
- Open upstream PRs: #32986, #32954, #33073, #32292, #31644, #33081, #31987, #33078, #33061,
  #31744, #33045, #33074, #33136, #33172, #33173.
