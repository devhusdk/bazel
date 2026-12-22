#!/usr/bin/env bash
# Let Bazel use its sandbox, free the disk, and name the larger disk in $GITHUB_ENV as AB_WORK, with
# the caches of Bazel beside it.
set -euo pipefail
sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=0
sudo rm -rf /usr/local/lib/android /usr/share/dotnet /opt/ghc /usr/local/.ghcup \
  /opt/hostedtoolcache/CodeQL /usr/share/swift
work=$RUNNER_TEMP/ab
avail() { df --output=avail -k "$1" | tail -n 1; }
if mountpoint -q /mnt && (($(avail /mnt) > $(avail "$RUNNER_TEMP"))); then
  work=/mnt/ab
fi
sudo mkdir -p "$work"
sudo chown "$(id -u):$(id -g)" "$work"
mkdir -p "$work/cache"
df -h "$work"
{
  echo "AB_WORK=$work"
  echo "XDG_CACHE_HOME=$work/cache"
  # rules_android would look for the SDK that was just deleted.
  for var in ANDROID_HOME ANDROID_SDK_ROOT ANDROID_NDK ANDROID_NDK_HOME ANDROID_NDK_ROOT ANDROID_NDK_LATEST_HOME; do
    echo "$var="
  done
} >>"$GITHUB_ENV"
