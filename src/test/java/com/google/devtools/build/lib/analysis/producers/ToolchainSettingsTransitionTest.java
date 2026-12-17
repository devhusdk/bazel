// Copyright 2026 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.analysis.producers;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.devtools.build.lib.analysis.ConfiguredTarget;
import com.google.devtools.build.lib.analysis.platform.ToolchainInfo;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetAndData;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ToolchainSettingsTransition} on toolchain dependencies. */
@RunWith(JUnit4.class)
public final class ToolchainSettingsTransitionTest extends BuildViewTestCase {
  private static final String FLAG = "--experimental_toolchain_propagate_settings";
  private static final Label DROPPED = Label.parseCanonicalUnchecked("//flags:dropped");
  private static final Label KEPT = Label.parseCanonicalUnchecked("//flags:kept");
  private static final Label NESTED = Label.parseCanonicalUnchecked("//flags/sub:nested");

  @Before
  public void writeToolchains() throws Exception {
    scratch.file(
        "flags/defs.bzl",
        """
        def _impl(ctx):
            return []

        string_flag = rule(implementation = _impl, build_setting = config.string(flag = True))
        """);
    scratch.file(
        "flags/BUILD",
        """
        load(":defs.bzl", "string_flag")

        string_flag(name = "dropped", build_setting_default = "default")

        string_flag(name = "kept", build_setting_default = "default")

        config_setting(
            name = "dropped_is_set",
            flag_values = {":dropped": "set"},
        )
        """);
    scratch.file(
        "flags/sub/BUILD",
        """
        load("//flags:defs.bzl", "string_flag")

        string_flag(name = "nested", build_setting_default = "default")
        """);
    scratch.file(
        "platforms/BUILD",
        """
        constraint_setting(name = "os")

        constraint_value(
            name = "os_linux",
            constraint_setting = ":os",
        )

        constraint_value(
            name = "os_mac",
            constraint_setting = ":os",
        )

        platform(
            name = "linux",
            constraint_values = [":os_linux"],
        )

        platform(
            name = "mac",
            constraint_values = [":os_mac"],
        )

        platform(
            name = "flagged",
            constraint_values = [":os_linux"],
            flags = ["--//flags:dropped=set"],
        )

        platform(
            name = "mapped",
            constraint_values = [":os_linux"],
        )
        """);
    scratch.file(
        "toolchain/defs.bzl",
        """
        def _toolchain_impl(ctx):
            return [platform_common.ToolchainInfo(data = ctx.attr.data)]

        test_toolchain = rule(
            implementation = _toolchain_impl,
            attrs = {"data": attr.string()},
        )

        def _consumer_impl(ctx):
            return []

        use_filtered = rule(
            implementation = _consumer_impl,
            toolchains = ["//toolchain:filtered_type"],
        )

        use_unfiltered = rule(
            implementation = _consumer_impl,
            toolchains = ["//toolchain:unfiltered_type"],
        )
        """);
    scratch.file(
        "toolchain/BUILD",
        """
        load(":defs.bzl", "test_toolchain")

        toolchain_type(name = "filtered_type")

        toolchain_type(name = "unfiltered_type")

        toolchain(
            name = "filtered",
            propagate_settings = ["//flags:kept", "//flags/sub/..."],
            toolchain = ":filtered_impl",
            toolchain_type = ":filtered_type",
        )

        toolchain(
            name = "unfiltered",
            toolchain = ":unfiltered_impl",
            toolchain_type = ":unfiltered_type",
        )

        DATA = select({
            "//flags:dropped_is_set": "set",
            "//conditions:default": "default",
        })

        test_toolchain(
            name = "filtered_impl",
            data = DATA,
        )

        test_toolchain(
            name = "unfiltered_impl",
            data = DATA,
        )
        """);
    scratch.file(
        "consumers/BUILD",
        """
        load("//toolchain:defs.bzl", "use_filtered", "use_unfiltered")

        use_filtered(name = "filtered")

        use_filtered(
            name = "filtered_mac",
            exec_compatible_with = ["//platforms:os_mac"],
        )

        use_unfiltered(name = "unfiltered")
        """);
    rewriteModuleDotBazel(
        """
        register_toolchains("//toolchain:all")
        register_execution_platforms("//platforms:linux", "//platforms:mac")
        """);
  }

  private void configure(String... options) throws Exception {
    useConfiguration(
        ImmutableList.<String>builder()
            .add("--platforms=//platforms:linux")
            .add(options)
            .build()
            .toArray(String[]::new));
  }

  private ConfiguredTargetAndData toolchain(String consumer) throws Exception {
    ConfiguredTarget target = getConfiguredTarget(consumer);
    return Iterables.getOnlyElement(
        getRuleContext(target).getToolchainContexts().contextMap().values().stream()
            .flatMap(context -> context.prerequisiteTargets().stream())
            .collect(toImmutableList()));
  }

  private ConfiguredTargetKey toolchainKey(String consumer) throws Exception {
    return (ConfiguredTargetKey) toolchain(consumer).getConfiguredTarget().getLookupKey();
  }

  private Object toolchainData(String consumer) throws Exception {
    return toolchain(consumer)
        .getConfiguredTarget()
        .get(ToolchainInfo.PROVIDER)
        .getValue("data");
  }

  @Test
  public void droppedSettings_shareToolchain() throws Exception {
    configure(FLAG, "--//flags:dropped=one");
    ConfiguredTargetKey one = toolchainKey("//consumers:filtered");
    configure(FLAG, "--//flags:dropped=two");
    ConfiguredTargetKey two = toolchainKey("//consumers:filtered");
    configure(FLAG);
    ConfiguredTargetKey none = toolchainKey("//consumers:filtered");

    assertThat(one).isEqualTo(two);
    assertThat(one).isEqualTo(none);
    assertThat(none.getConfigurationKey())
        .isEqualTo(getConfiguredTarget("//consumers:filtered").getConfigurationKey());
  }

  @Test
  public void listedSettings_splitToolchain() throws Exception {
    configure(FLAG, "--//flags:kept=one", "--//flags/sub:nested=one", "--//flags:dropped=one");
    ConfiguredTargetKey one = toolchainKey("//consumers:filtered");
    configure(FLAG, "--//flags:kept=two", "--//flags/sub:nested=one", "--//flags:dropped=one");
    ConfiguredTargetKey keptTwo = toolchainKey("//consumers:filtered");
    configure(FLAG, "--//flags:kept=one", "--//flags/sub:nested=two", "--//flags:dropped=one");
    ConfiguredTargetKey nestedTwo = toolchainKey("//consumers:filtered");

    assertThat(one.getConfigurationKey().getOptions().getStarlarkOptions())
        .containsExactly(KEPT, "one", NESTED, "one");
    assertThat(keptTwo).isNotEqualTo(one);
    assertThat(nestedTwo).isNotEqualTo(one);
  }

  @Test
  public void executionPlatforms_keepToolchainsApart() throws Exception {
    configure(FLAG, "--//flags:dropped=one");

    ConfiguredTargetKey linux = toolchainKey("//consumers:filtered");
    ConfiguredTargetKey mac = toolchainKey("//consumers:filtered_mac");

    assertThat(linux.getConfigurationKey()).isEqualTo(mac.getConfigurationKey());
    assertThat(linux.getExecutionPlatformLabel())
        .isEqualTo(Label.parseCanonicalUnchecked("//platforms:linux"));
    assertThat(mac.getExecutionPlatformLabel())
        .isEqualTo(Label.parseCanonicalUnchecked("//platforms:mac"));
  }

  @Test
  public void platformFlags_survive() throws Exception {
    configure(FLAG, "--platforms=//platforms:flagged");

    ConfiguredTargetKey toolchain = toolchainKey("//consumers:filtered");

    assertThat(toolchain.getConfigurationKey().getOptions().getStarlarkOptions())
        .containsExactly(DROPPED, "set");
    assertThat(toolchainData("//consumers:filtered")).isEqualTo("set");
  }

  @Test
  public void platformMappings_survive() throws Exception {
    scratch.file(
        "platform_mappings",
        """
        platforms:
          //platforms:mapped
            --//flags:dropped=set
        """);
    invalidatePackages(false);
    configure(FLAG, "--platforms=//platforms:mapped");

    assertThat(toolchainData("//consumers:filtered")).isEqualTo("set");
  }

  @Test
  public void droppedSetting_selectsDefault() throws Exception {
    configure(FLAG, "--//flags:dropped=set");

    assertThat(toolchainData("//consumers:filtered")).isEqualTo("default");
    assertThat(toolchainData("//consumers:unfiltered")).isEqualTo("set");
  }

  @Test
  public void unsetPropagateSettings_keepsConfiguration() throws Exception {
    configure(FLAG, "--//flags:dropped=set");

    assertThat(toolchainKey("//consumers:unfiltered").getConfigurationKey())
        .isEqualTo(getConfiguredTarget("//consumers:unfiltered").getConfigurationKey());
  }

  @Test
  public void flagDisabled_keepsConfiguration() throws Exception {
    configure("--//flags:dropped=set");

    assertThat(toolchainKey("//consumers:filtered").getConfigurationKey())
        .isEqualTo(getConfiguredTarget("//consumers:filtered").getConfigurationKey());
    assertThat(toolchainData("//consumers:filtered")).isEqualTo("set");
  }
}
