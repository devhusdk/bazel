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

"""A module extension that brings in prebuilt ProGuard allowlister binaries.

@bazel_tools//tools/jdk:proguard_allowlister is the default `proguard_allowlister`
of rules_java's `java_toolchain`, so every Java build analyzes it in the exec
configuration. Building it from source needs a C++ toolchain for the execution
platform, which Java-only builds may not have. java_tools ships the binary
prebuilt since v23.0 (https://github.com/bazelbuild/bazel/pull/32318); this
fetches it from those archives so that it doesn't depend on which java_tools
version the resolved rules_java uses.

Remove once the rules_java version in MODULE.tools pins java_tools >= v23.0 and
selects the prebuilt itself (https://github.com/bazelbuild/bazel/issues/32316).
"""

load("@bazel_tools//tools/build_defs/repo:http.bzl", "http_archive")

_JAVA_TOOLS_VERSION = "v23.0"

# The archives are the same files as rules_java's @remote_java_tools_<platform>
# for this java_tools version, so the repository cache shares them.
_ARCHIVES = {
    "darwin_arm64": ("19ae285d613c7ae6ac48934e3eb4b1369f71be78d73f7a2ec0cb65fe3a4d547e", "proguard_allowlister"),
    "darwin_x86_64": ("23c55ad8290b418629363635a9e731fcd40f2bf61d1fdd770a3e3e8f076af105", "proguard_allowlister"),
    "linux": ("736012c3a4001eaace7bb256550f2e0bb22a7c070a2291a10bcee785f6f3c607", "proguard_allowlister"),
    "linux_aarch64": ("787e1acbe823ee9f66072db153d96f495ff63763e450ee9858545a41b1711229", "proguard_allowlister"),
    "windows": ("a1f7cb82d1e672c8ae4111b181f82c3d9748bc003255a53c5a5bd43e9f3596ad", "proguard_allowlister.exe"),
}

_BUILD = """\
filegroup(
    name = "proguard_allowlister",
    srcs = ["java_tools/tools/jdk/{binary}"],
    visibility = ["//visibility:public"],
)
"""

def _proguard_allowlister_extension_impl(ctx):
    for platform, (sha256, binary) in _ARCHIVES.items():
        archive = "java_tools_{platform}-{version}.zip".format(
            platform = platform,
            version = _JAVA_TOOLS_VERSION,
        )
        http_archive(
            name = "remote_proguard_allowlister_" + platform,
            sha256 = sha256,
            urls = [
                "https://mirror.bazel.build/bazel_java_tools/releases/java/{version}/{archive}".format(
                    version = _JAVA_TOOLS_VERSION,
                    archive = archive,
                ),
                "https://github.com/bazelbuild/java_tools/releases/download/java_{version}/{archive}".format(
                    version = _JAVA_TOOLS_VERSION,
                    archive = archive,
                ),
            ],
            build_file_content = _BUILD.format(binary = binary),
        )
    return ctx.extension_metadata(reproducible = True)

proguard_allowlister_extension = module_extension(
    implementation = _proguard_allowlister_extension_impl,
)
