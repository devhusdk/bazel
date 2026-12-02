#!/usr/bin/env bash
#
# Copyright 2026 The Bazel Authors. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Tests that Java-only builds don't need a C++ toolchain for the execution
# platform. The Java toolchain's tools, including its default
# proguard_allowlister, must not be built from C++ sources there.
#

set -euo pipefail

# --- begin runfiles.bash initialization ---
if [[ ! -d "${RUNFILES_DIR:-/dev/null}" && ! -f "${RUNFILES_MANIFEST_FILE:-/dev/null}" ]]; then
    if [[ -f "$0.runfiles_manifest" ]]; then
      export RUNFILES_MANIFEST_FILE="$0.runfiles_manifest"
    elif [[ -f "$0.runfiles/MANIFEST" ]]; then
      export RUNFILES_MANIFEST_FILE="$0.runfiles/MANIFEST"
    elif [[ -f "$0.runfiles/bazel_tools/tools/bash/runfiles/runfiles.bash" ]]; then
      export RUNFILES_DIR="$0.runfiles"
    fi
fi
if [[ -f "${RUNFILES_DIR:-/dev/null}/bazel_tools/tools/bash/runfiles/runfiles.bash" ]]; then
  source "${RUNFILES_DIR}/bazel_tools/tools/bash/runfiles/runfiles.bash"
elif [[ -f "${RUNFILES_MANIFEST_FILE:-/dev/null}" ]]; then
  source "$(grep -m1 "^bazel_tools/tools/bash/runfiles/runfiles.bash " \
            "$RUNFILES_MANIFEST_FILE" | cut -d ' ' -f 2-)"
else
  echo >&2 "ERROR: cannot find @bazel_tools//tools/bash/runfiles:runfiles.bash"
  exit 1
fi
# --- end runfiles.bash initialization ---

source "$(rlocation "io_bazel/src/test/shell/integration_test_setup.sh")" \
  || { echo "integration_test_setup.sh not found!" >&2; exit 1; }

function disable_cc_toolchain() {
  # Makes rules_cc's autoconfigured toolchain match no platform, so no C++
  # toolchain resolves.
  add_to_bazelrc "common --repo_env=BAZEL_DO_NOT_DETECT_CPP_TOOLCHAIN=1"
  add_to_bazelrc "common --repo_env=BAZEL_NO_APPLE_CPP_TOOLCHAIN=1"
}

function expect_no_cc_toolchain() {
  # Guards against the tests passing because a C++ toolchain is available.
  add_rules_cc "MODULE.bazel"
  mkdir -p cc
  cat >cc/BUILD <<'EOF2'
load("@rules_cc//cc:cc_binary.bzl", "cc_binary")

cc_binary(
    name = "main",
    srcs = ["main.cc"],
)
EOF2
  echo "int main() { return 0; }" >cc/main.cc
  bazel cquery //cc:main &>"${TEST_log}" \
      && fail "Expected no C++ toolchain to resolve"
  expect_log "No matching toolchains found for types:"
  expect_log "@bazel_tools//tools/cpp:toolchain_type"
}

function write_java_package() {
  add_rules_java "MODULE.bazel"
  mkdir -p java/main
  cat >java/main/BUILD <<'EOF2'
load("@rules_java//java:java_binary.bzl", "java_binary")
load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_test.bzl", "java_test")
load(":proguard_specs.bzl", "proguard_specs")

java_library(
    name = "greeting",
    srcs = ["Greeting.java"],
    proguard_specs = ["greeting.pgcfg"],
)

java_binary(
    name = "Hello",
    srcs = ["Hello.java"],
    main_class = "main.Hello",
    deps = [":greeting"],
)

java_test(
    name = "HelloTest",
    srcs = ["HelloTest.java"],
    main_class = "main.HelloTest",
    use_testrunner = False,
    deps = [":greeting"],
)

proguard_specs(
    name = "greeting_specs",
    dep = ":greeting",
)
EOF2
  cat >java/main/proguard_specs.bzl <<'EOF2'
load("@rules_java//java/common:proguard_spec_info.bzl", "ProguardSpecInfo")

def _impl(ctx):
    return [DefaultInfo(files = ctx.attr.dep[ProguardSpecInfo].specs)]

# Builds the validated proguard specs of a java_library, which runs the Java
# toolchain's proguard_allowlister.
proguard_specs = rule(
    implementation = _impl,
    attrs = {"dep": attr.label(providers = [ProguardSpecInfo])},
)
EOF2
  cat >java/main/greeting.pgcfg <<'EOF2'
  -keep class main.Greeting { *; }
EOF2
  cat >java/main/Greeting.java <<'EOF2'
package main;

public class Greeting {
  public static String get() {
    return "Hello from Java without a C++ toolchain";
  }
}
EOF2
  cat >java/main/Hello.java <<'EOF2'
package main;

public class Hello {
  public static void main(String[] args) {
    System.out.println(Greeting.get());
  }
}
EOF2
  cat >java/main/HelloTest.java <<'EOF2'
package main;

public class HelloTest {
  public static void main(String[] args) {
    if (!Greeting.get().startsWith("Hello")) {
      System.exit(1);
    }
  }
}
EOF2
}

function test_java_binary_and_test_without_cc_toolchain() {
  disable_cc_toolchain
  write_java_package
  expect_no_cc_toolchain

  bazel run //java/main:Hello &>"${TEST_log}" \
      || fail "java_binary failed without a C++ toolchain"
  expect_log "Hello from Java without a C++ toolchain"
  expect_not_log "No matching toolchains found"

  bazel test //java/main:HelloTest &>"${TEST_log}" \
      || fail "java_test failed without a C++ toolchain"
}

function test_proguard_specs_validated_without_cc_toolchain() {
  disable_cc_toolchain
  write_java_package
  expect_no_cc_toolchain

  bazel build //java/main:greeting_specs &>"${TEST_log}" \
      || fail "Validating proguard specs failed without a C++ toolchain"
  local spec
  spec="$(bazel cquery --output=files //java/main:greeting_specs 2>/dev/null)"
  [[ "${spec}" == */validated_proguard/* ]] || fail "Unexpected specs: ${spec}"
  # The allowlister accepts the leading whitespace and copies the rules.
  grep -q "^# Merged from " "${spec}" \
      || fail "Spec not written by the allowlister: $(cat "${spec}")"
  grep -qF -- "-keep class main.Greeting { *; }" "${spec}" \
      || fail "Unexpected validated spec: $(cat "${spec}")"
}

run_suite "Java builds without a C++ toolchain"
