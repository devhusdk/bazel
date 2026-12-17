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
package com.google.devtools.build.lib.analysis.platform;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.EqualsTester;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CommonOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.common.options.Options;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests of {@link PlatformValue.Key}. */
@RunWith(JUnit4.class)
public final class PlatformValueKeyTest {
  private static final Label PLATFORM = Label.parseCanonicalUnchecked("//platforms:linux");

  private static BuildOptions options(boolean checkVisibility, String... aliases) {
    CoreOptions coreOptions = Options.getDefaults(CoreOptions.class);
    coreOptions.checkVisibility = checkVisibility;
    var aliasEntries = ImmutableList.<Map.Entry<String, Label>>builder();
    for (String alias : aliases) {
      aliasEntries.add(Map.entry(alias, Label.parseCanonicalUnchecked("//flags:" + alias)));
    }
    coreOptions.commandLineFlagAliases = aliasEntries.build();
    return BuildOptions.builder().addFragmentOptions(coreOptions).build();
  }

  @Test
  public void equalAliasesOfDistinctOptions_areInterned() {
    BuildOptions first = options(true, "foo", "bar");
    BuildOptions second = options(true, "foo", "bar");

    assertThat(second.get(CoreOptions.class).getCommandLineFlagAliases())
        .isSameInstanceAs(first.get(CoreOptions.class).getCommandLineFlagAliases());
    assertThat(PlatformValue.key(PLATFORM, second))
        .isSameInstanceAs(PlatformValue.key(PLATFORM, first));
  }

  @Test
  public void equalKeysWithDistinctAliasMaps_areInternedAndHashEqually() {
    BuildOptions options = options(true, "foo", "bar");
    ImmutableMap<String, Label> aliases =
        options.get(CoreOptions.class).getCommandLineFlagAliases();
    // An equal map that isn't the interned instance.
    ImmutableMap<String, Label> aliasesCopy =
        ImmutableMap.<String, Label>builder().putAll(aliases).buildOrThrow();
    assertThat(aliasesCopy).isNotSameInstanceAs(aliases);
    BuildOptions noConfigOptions = CommonOptions.noConfigOptions(options);

    PlatformValue.Key first = PlatformValue.Key.create(PLATFORM, aliases, noConfigOptions);
    PlatformValue.Key second = PlatformValue.Key.create(PLATFORM, aliasesCopy, noConfigOptions);

    assertThat(second).isEqualTo(first);
    assertThat(second.hashCode()).isEqualTo(first.hashCode());
    assertThat(second).isSameInstanceAs(first);
  }

  @Test
  public void equality_comparesAllComponents() {
    new EqualsTester()
        .addEqualityGroup(
            PlatformValue.key(PLATFORM, options(true, "foo")),
            PlatformValue.key(PLATFORM, options(true, "foo")))
        .addEqualityGroup(
            PlatformValue.key(Label.parseCanonicalUnchecked("//platforms:mac"), options(true, "foo")))
        // Same number of aliases, so the same hash code, but still a different key.
        .addEqualityGroup(PlatformValue.key(PLATFORM, options(true, "baz")))
        .addEqualityGroup(PlatformValue.key(PLATFORM, options(true, "foo", "bar")))
        .addEqualityGroup(PlatformValue.key(PLATFORM, options(true)))
        // A different no-config configuration.
        .addEqualityGroup(PlatformValue.key(PLATFORM, options(false, "foo")))
        .testEquals();
  }
}
