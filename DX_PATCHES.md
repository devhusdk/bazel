Patched Bazel 9.3.3 for rules_dx. Bazelisk: put `devhusdk/<tag>` in `.bazelversion`.

The build label is `9.3.3 dx.N` (space, not dash): Bazel's `bazel_compatibility` check and
`bazel_features` then treat it as release 9.3.3. A `-dx.N` suffix would make `bazel_features`
consider it a prerelease that sorts below 9.3.3.

Base: tag 9.3.3 with the `release-9.4.0` branch merged in (all `[9.4.0]` cherry-picks).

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
- Garbage collection for the repository cache (#33000).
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
