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
package com.google.devtools.build.lib.remote;

import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.util.concurrent.AsyncCallable;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.concurrent.Executor;

/**
 * Limits the number of remote cache requests that are in flight at once.
 *
 * <p>A request is only sent once it fits within the limit, so a deadline that starts when it is
 * sent doesn't count the time it waited for other requests. Waiting requests of {@link
 * Priority#HIGH} are sent before those of {@link Priority#NORMAL}, each in the order they were
 * submitted. A waiting request that doesn't fit yet holds back all after it, so that one made of
 * many requests isn't starved by single ones.
 */
final class RemoteRequestLimiter {
  enum Priority {
    HIGH,
    NORMAL
  }

  private final int maxInFlight;
  private final Executor executor;

  @GuardedBy("this")
  private int inFlight;

  @GuardedBy("this")
  private final EnumMap<Priority, ArrayDeque<Waiting<?>>> waiting = new EnumMap<>(Priority.class);

  /**
   * @param maxInFlight the maximum number of requests in flight, or 0 for no limit
   * @param executor sends the requests that had to wait, so that they aren't sent on the thread
   *     that completed an earlier request, which may be a network thread
   */
  RemoteRequestLimiter(int maxInFlight, Executor executor) {
    this.maxInFlight = maxInFlight > 0 ? maxInFlight : Integer.MAX_VALUE;
    this.executor = executor;
    for (var priority : Priority.values()) {
      waiting.put(priority, new ArrayDeque<>());
    }
  }

  /**
   * Calls {@code send} once the given number of requests fits within the limit, right away if it
   * does now, and returns its result. A larger number counts as the limit.
   *
   * <p>The requests count as in flight until the future returned by {@code send} is done.
   * Cancelling the returned future before then removes the requests from the queue or cancels the
   * future returned by {@code send}.
   */
  <T> ListenableFuture<T> submit(Priority priority, int requests, AsyncCallable<T> send) {
    var request = new Waiting<>(Math.min(requests, maxInFlight), send);
    boolean sendNow;
    synchronized (this) {
      sendNow = request.weight == 0 || (nothingWaiting() && fits(request));
      if (sendNow) {
        inFlight += request.weight;
      } else {
        waiting.get(priority).add(request);
      }
    }
    if (sendNow) {
      request.send();
    } else {
      request.result.addListener(
          () -> {
            if (request.result.isCancelled()) {
              remove(priority, request);
            }
          },
          directExecutor());
    }
    return request.result;
  }

  private void remove(Priority priority, Waiting<?> request) {
    ArrayList<Waiting<?>> toSend;
    synchronized (this) {
      if (!waiting.get(priority).remove(request)) {
        return;
      }
      toSend = pollSendable();
    }
    toSend.forEach(r -> executor.execute(r::send));
  }

  private void release(int weight) {
    ArrayList<Waiting<?>> toSend;
    synchronized (this) {
      inFlight -= weight;
      toSend = pollSendable();
    }
    toSend.forEach(r -> executor.execute(r::send));
  }

  @GuardedBy("this")
  private ArrayList<Waiting<?>> pollSendable() {
    var sendable = new ArrayList<Waiting<?>>();
    for (var queue : waiting.values()) {
      while (!queue.isEmpty()) {
        if (!fits(queue.peek())) {
          return sendable;
        }
        var request = queue.poll();
        inFlight += request.weight;
        sendable.add(request);
      }
    }
    return sendable;
  }

  @GuardedBy("this")
  private boolean nothingWaiting() {
    return waiting.values().stream().allMatch(ArrayDeque::isEmpty);
  }

  @GuardedBy("this")
  private boolean fits(Waiting<?> request) {
    return request.weight <= maxInFlight - inFlight;
  }

  private final class Waiting<T> {
    private final int weight;
    private final AsyncCallable<T> send;
    private final SettableFuture<T> result = SettableFuture.create();

    private Waiting(int weight, AsyncCallable<T> send) {
      this.weight = weight;
      this.send = send;
    }

    private void send() {
      if (result.isCancelled()) {
        release(weight);
        return;
      }
      ListenableFuture<T> sent;
      try {
        sent = send.call();
      } catch (Exception e) {
        sent = immediateFailedFuture(e);
      }
      sent.addListener(() -> release(weight), directExecutor());
      // Cancels the sent future if the result was cancelled in the meantime.
      result.setFuture(sent);
    }
  }
}
