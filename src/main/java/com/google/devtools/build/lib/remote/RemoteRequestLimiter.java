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
 * Priority#HIGH} are sent before those of {@link Priority#NORMAL}, and those before the ones of
 * {@link Priority#LOW}, each in the order they were submitted. A waiting request that doesn't fit
 * yet holds back all after it, so that one made of many requests isn't starved by single ones.
 *
 * <p>Requests of {@link Priority#LOW} take at most half of the limit, and a request of another
 * priority counts as at most what they leave. So requests of {@link Priority#LOW} never delay the
 * others while those use less than the other half, and one made of many requests never waits for
 * them, however long they take.
 */
final class RemoteRequestLimiter {
  enum Priority {
    HIGH,
    NORMAL,
    LOW
  }

  private final int maxInFlight;
  private final int maxLowInFlight;
  private final Executor executor;

  @GuardedBy("this")
  private int inFlight;

  @GuardedBy("this")
  private int lowInFlight;

  @GuardedBy("this")
  private final EnumMap<Priority, ArrayDeque<Waiting<?>>> waiting = new EnumMap<>(Priority.class);

  /**
   * @param maxInFlight the maximum number of requests in flight, or 0 for no limit
   * @param executor sends the requests that had to wait, so that they aren't sent on the thread
   *     that completed an earlier request, which may be a network thread
   */
  RemoteRequestLimiter(int maxInFlight, Executor executor) {
    this.maxInFlight = maxInFlight > 0 ? maxInFlight : Integer.MAX_VALUE;
    // With a limit of 1, all priorities share the only place.
    this.maxLowInFlight = Math.max(1, this.maxInFlight / 2);
    this.executor = executor;
    for (var priority : Priority.values()) {
      waiting.put(priority, new ArrayDeque<>());
    }
  }

  /**
   * Calls {@code send} once the given number of requests fits within the limit, right away if it
   * does now, and returns its result. A larger number counts as the limit for its priority at the
   * time it is sent.
   *
   * <p>The requests count as in flight until the future returned by {@code send} is done.
   * Cancelling the returned future before then removes the requests from the queue or cancels the
   * future returned by {@code send}.
   */
  <T> ListenableFuture<T> submit(Priority priority, int requests, AsyncCallable<T> send) {
    var request = new Waiting<>(priority, requests, send);
    if (requests == 0) {
      request.send();
      return request.result;
    }
    ArrayList<Waiting<?>> toSend;
    synchronized (this) {
      waiting.get(priority).add(request);
      // Usually sends just this request, or none if it or a request before it doesn't fit. A
      // request of LOW priority may wait while one of another priority fits.
      toSend = pollSendable();
    }
    toSend.stream().filter(r -> r != request).forEach(r -> executor.execute(r::send));
    if (toSend.contains(request)) {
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

  private void release(Waiting<?> request) {
    ArrayList<Waiting<?>> toSend;
    synchronized (this) {
      inFlight -= request.weight;
      if (request.priority == Priority.LOW) {
        lowInFlight -= request.weight;
      }
      toSend = pollSendable();
    }
    toSend.forEach(r -> executor.execute(r::send));
  }

  @GuardedBy("this")
  private ArrayList<Waiting<?>> pollSendable() {
    var sendable = new ArrayList<Waiting<?>>();
    for (var queue : waiting.values()) {
      while (!queue.isEmpty()) {
        var request = queue.peek();
        int weight = weight(request);
        if (weight > maxInFlight - inFlight
            || (request.priority == Priority.LOW && weight > maxLowInFlight - lowInFlight)) {
          return sendable;
        }
        queue.poll();
        request.weight = weight;
        inFlight += weight;
        if (request.priority == Priority.LOW) {
          lowInFlight += weight;
        }
        sendable.add(request);
      }
    }
    return sendable;
  }

  /** The number of requests that the given request counts as if it is sent now. */
  @GuardedBy("this")
  private int weight(Waiting<?> request) {
    if (request.priority == Priority.LOW) {
      return Math.min(request.requests, maxLowInFlight);
    }
    // Counting as at most what LOW requests leave lets it go once the requests of other
    // priorities are done, without waiting for the LOW requests in flight.
    return Math.min(request.requests, Math.max(1, maxInFlight - lowInFlight));
  }

  private final class Waiting<T> {
    private final Priority priority;
    private final int requests;
    private final AsyncCallable<T> send;
    private final SettableFuture<T> result = SettableFuture.create();

    /** The number of requests it counts as since it was sent, accessed with the lock held. */
    private int weight;

    private Waiting(Priority priority, int requests, AsyncCallable<T> send) {
      this.priority = priority;
      this.requests = requests;
      this.send = send;
    }

    private void send() {
      if (result.isCancelled()) {
        release(this);
        return;
      }
      ListenableFuture<T> sent;
      try {
        sent = send.call();
      } catch (Exception e) {
        sent = immediateFailedFuture(e);
      } catch (Error e) {
        release(this);
        result.setException(e);
        throw e;
      }
      sent.addListener(() -> release(this), directExecutor());
      // Cancels the sent future if the result was cancelled in the meantime.
      result.setFuture(sent);
    }
  }
}
