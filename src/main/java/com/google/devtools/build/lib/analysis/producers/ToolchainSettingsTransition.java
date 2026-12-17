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

import static com.google.common.collect.ImmutableSet.toImmutableSet;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.BuildOptionsView;
import com.google.devtools.build.lib.analysis.config.CoreOptionConverters.CustomFlagMatcher;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.config.transitions.PatchTransition;
import com.google.devtools.build.lib.analysis.starlark.FunctionTransitionUtil;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.events.EventHandler;

/**
 * Drops the Starlark options that a toolchain's {@code propagate_settings} doesn't match from the
 * configuration of the target that requested the toolchain.
 *
 * <p>The scope of a dropped option is dropped too, since it is part of the configuration checksum
 * and would otherwise keep targets that differ only in dropped options from sharing a toolchain.
 */
final class ToolchainSettingsTransition implements PatchTransition {
  private final ImmutableList<String> propagateSettings;
  private final CustomFlagMatcher matcher;

  ToolchainSettingsTransition(ImmutableList<String> propagateSettings) {
    this.propagateSettings = propagateSettings;
    this.matcher = CustomFlagMatcher.of(propagateSettings);
  }

  @Override
  public ImmutableSet<Class<? extends FragmentOptions>> requiresOptionFragments() {
    return ImmutableSet.of(CoreOptions.class);
  }

  @Override
  public BuildOptions patch(BuildOptionsView options, EventHandler eventHandler) {
    BuildOptions fromOptions = options.underlying();
    ImmutableSet<Label> dropped =
        Sets.union(
                fromOptions.getStarlarkOptions().keySet(),
                fromOptions.getScopeTypeMap().keySet())
            .stream()
            .filter(setting -> !matcher.matches(setting))
            .collect(toImmutableSet());
    if (dropped.isEmpty()) {
      return fromOptions;
    }
    BuildOptions.Builder builder = fromOptions.toBuilder();
    dropped.forEach(builder::removeStarlarkOption);
    BuildOptions toOptions = builder.build();
    // In legacy mode the output directory only reflects options listed as affected by a Starlark
    // transition, so the dropped options must be listed to keep this configuration's outputs apart.
    if (toOptions
        .get(CoreOptions.class)
        .outputDirectoryNamingScheme
        .equals(CoreOptions.OutputDirectoryNamingScheme.LEGACY)) {
      FunctionTransitionUtil.updateAffectedByStarlarkTransition(
          toOptions.get(CoreOptions.class),
          FunctionTransitionUtil.getAffectedByStarlarkTransitionViaDiff(toOptions, fromOptions));
    }
    return toOptions;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ToolchainSettingsTransition that
        && propagateSettings.equals(that.propagateSettings);
  }

  @Override
  public int hashCode() {
    return propagateSettings.hashCode();
  }

  @Override
  public String toString() {
    return String.format("ToolchainSettingsTransition{propagateSettings=%s}", propagateSettings);
  }
}
