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
package com.google.devtools.build.lib.skyframe;

import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.buildeventstream.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventContext;
import com.google.devtools.build.lib.buildeventstream.BuildEventIdUtil;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEventId;
import com.google.devtools.build.lib.buildeventstream.GenericBuildEvent;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.events.ExtendedEventHandler;
import com.google.devtools.build.lib.packages.NoSuchTargetException;
import java.util.Collection;

/**
 * Event indicating that a target refers to a label whose package was loaded, but doesn't have such
 * a target.
 *
 * <p>This can be posted several times for a label, but the build event stream only has the first of
 * these events. So the message must not name the target that has the reference.
 */
public record MissingTargetEvent(Label label, String message) implements BuildEvent {

  /**
   * Posts an event if {@code e}, the error for a reference to a label, or one of its causes says
   * that the target doesn't exist.
   */
  public static void maybePost(ExtendedEventHandler handler, Throwable e) {
    for (Throwable cause : Throwables.getCausalChain(e)) {
      if (cause instanceof NoSuchTargetException noSuchTarget
          && !noSuchTarget.hasTarget()
          && noSuchTarget.getLabel() != null) {
        handler.post(new MissingTargetEvent(noSuchTarget.getLabel(), noSuchTarget.getMessage()));
        return;
      }
    }
  }

  @Override
  public BuildEventId getEventId() {
    // This needs to match LoadingFailedCause.getIdProto.
    return BuildEventIdUtil.unconfiguredLabelId(label);
  }

  @Override
  public Collection<BuildEventId> getChildrenEvents() {
    return ImmutableList.of();
  }

  @Override
  public BuildEventStreamProtos.BuildEvent asStreamProto(BuildEventContext context) {
    return GenericBuildEvent.protoChaining(this)
        .setAborted(
            BuildEventStreamProtos.Aborted.newBuilder()
                .setReason(BuildEventStreamProtos.Aborted.AbortReason.LOADING_FAILURE)
                .setDescription(message))
        .build();
  }

  /** The error stays in Skyframe, so a later command that finds the reference must report it too. */
  @Override
  public boolean storeForReplay() {
    return true;
  }
}
