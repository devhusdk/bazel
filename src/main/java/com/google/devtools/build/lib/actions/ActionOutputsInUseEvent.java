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
package com.google.devtools.build.lib.actions;

import com.google.devtools.build.lib.events.ExtendedEventHandler.Postable;

/**
 * Posted when the previous outputs of an action couldn't be deleted before executing it, which on
 * Windows happens while a process uses one of them.
 *
 * <p>Subscribers must release the files that Bazel's own idle processes use before they return,
 * because the outputs are then deleted again.
 */
public record ActionOutputsInUseEvent(ActionExecutionMetadata action) implements Postable {}
