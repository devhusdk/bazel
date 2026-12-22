#!/usr/bin/env bash
# prepare.sh COMMIT SOURCES: prepares the runner and checks out the commit that the measured releases
# build.
set -euo pipefail
commit=$1 sources=$2
sudo rm -rf /usr/share/dotnet /usr/local/lib/android /opt/ghc /opt/hostedtoolcache/CodeQL
# rules_android fails if these point to an SDK that isn't there.
printf '%s=\n' ANDROID_HOME ANDROID_SDK_ROOT ANDROID_NDK_HOME >>"$GITHUB_ENV"
# Without user namespaces, Bazel has no linux-sandbox.
sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=0
git init -q "$sources"
git -C "$sources" fetch -q --depth=1 "https://github.com/$GITHUB_REPOSITORY" "$commit"
git -C "$sources" checkout -q --detach FETCH_HEAD
