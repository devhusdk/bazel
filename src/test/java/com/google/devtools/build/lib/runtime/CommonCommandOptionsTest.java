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
package com.google.devtools.build.lib.runtime;

import static com.google.common.truth.Truth.assertThat;

import com.google.devtools.common.options.OptionsParser;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link CommonCommandOptions}. */
@RunWith(JUnit4.class)
public class CommonCommandOptionsTest {

  private static CommonCommandOptions parse(String... args) throws Exception {
    OptionsParser parser =
        OptionsParser.builder().optionsClasses(CommonCommandOptions.class).build();
    parser.parse(args);
    return parser.getOptions(CommonCommandOptions.class);
  }

  @Test
  public void rulesDxRequiresPatchedBazel_defaultsToFalse() throws Exception {
    assertThat(parse().rulesDxRequiresPatchedBazel).isFalse();
  }

  @Test
  public void rulesDxRequiresPatchedBazel_parses() throws Exception {
    assertThat(parse("--rules_dx_requires_patched_bazel").rulesDxRequiresPatchedBazel).isTrue();
    assertThat(parse("--norules_dx_requires_patched_bazel").rulesDxRequiresPatchedBazel)
        .isFalse();
  }
}
