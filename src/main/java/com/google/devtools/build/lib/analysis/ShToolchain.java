// Copyright 2018 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.analysis;

import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.constraints.ConstraintConstants;
import com.google.devtools.build.lib.analysis.platform.PlatformInfo;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.packages.BuildType;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.vfs.PathFragment;
import javax.annotation.Nullable;

/** Class to work with the shell toolchain, e.g. get the shell interpreter's path. */
public final class ShToolchain {

  /** The implicit attribute through which rules depend on {@code --shell_executable_target}. */
  public static final String SHELL_EXECUTABLE_TARGET_ATTR = ":shell_executable_target";

  /**
   * The shell of an action: the path to put on its command line, and the inputs the action needs
   * to run it.
   */
  public record Shell(PathFragment executable, NestedSet<Artifact> inputs) {}

  /**
   * Returns the shell for a shell action of the rule: the executable of {@code
   * --shell_executable_target} with its files and default runfiles as inputs if the rule depends
   * on it and it is compatible with the rule's execution platform, else the path {@link
   * #getPathForPlatform} returns, with no inputs.
   */
  public static Shell getShell(RuleContext ruleContext, @Nullable PlatformInfo platformInfo) {
    Shell fromPath =
        new Shell(
            getPathForPlatform(ruleContext.getConfiguration(), platformInfo),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    TransitiveInfoCollection target =
        ruleContext.isAttrDefined(SHELL_EXECUTABLE_TARGET_ATTR, BuildType.LABEL)
            ? ruleContext.getPrerequisite(SHELL_EXECUTABLE_TARGET_ATTR)
            : null;
    if (target == null || target.get(IncompatiblePlatformProvider.PROVIDER) != null) {
      return fromPath;
    }
    FilesToRunProvider filesToRun = target.getProvider(FilesToRunProvider.class);
    Artifact executable = filesToRun == null ? null : filesToRun.getExecutable();
    if (executable == null) {
      ruleContext.ruleError(
          String.format(
              "--shell_executable_target=%s is not an executable target", target.getLabel()));
      return fromPath;
    }
    NestedSetBuilder<Artifact> inputs = NestedSetBuilder.stableOrder();
    inputs.add(executable);
    inputs.addTransitive(target.getProvider(FileProvider.class).getFilesToBuild());
    RunfilesProvider runfiles = target.getProvider(RunfilesProvider.class);
    if (runfiles != null) {
      inputs.addTransitive(runfiles.getDefaultRunfiles().getAllArtifacts());
    }
    return new Shell(executable.getExecPath(), inputs.build());
  }

  /** Returns the default shell executable's path for the host OS. */
  public static PathFragment getPathForHost(BuildConfigurationValue config) {
    return getPathForPlatform(config, /* platformInfo= */ null);
  }

  /**
   * Returns the shell executable's path. Prefers, in order
   *
   * <p>1) the default path set by {@code --shell_executable}
   *
   * <p>2) the path for the provided platform if not null
   *
   * <p>3) the path for the host platform
   *
   * <p>4) a hard-coded default path.
   */
  public static PathFragment getPathForPlatform(
      BuildConfigurationValue config, @Nullable PlatformInfo platformInfo) {
    ShellConfiguration shellConfiguration = config.getFragment(ShellConfiguration.class);

    if (shellConfiguration != null && shellConfiguration.getOptionsBasedDefault() != null) {
      return shellConfiguration.getOptionsBasedDefault();
    }

    return ShellConfiguration.getShellExecutable(
            ConstraintConstants.getOsFromConstraintsOrHost(platformInfo))
        .or(() -> ShellConfiguration.getShellExecutable(OS.UNKNOWN))
        .orElseThrow();
  }

  private ShToolchain() {}
}
