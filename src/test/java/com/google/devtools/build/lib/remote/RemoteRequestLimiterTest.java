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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.junit.Assert.assertThrows;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.remote.RemoteRequestLimiter.Priority;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class RemoteRequestLimiterTest {
  private final List<String> sent = new ArrayList<>();

  /** A request that is answered by completing {@link #response}. */
  private final class Request {
    private final SettableFuture<String> response = SettableFuture.create();
    private final ListenableFuture<String> result;

    Request(RemoteRequestLimiter limiter, String name, Priority priority, int requests) {
      result =
          limiter.submit(
              priority,
              requests,
              () -> {
                sent.add(name);
                return response;
              });
    }
  }

  @Test
  public void submit_beyondLimit_sendsOnceEarlierRequestIsDone() throws Exception {
    var limiter = new RemoteRequestLimiter(2, directExecutor());

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    new Request(limiter, "second", Priority.NORMAL, 1);
    var third = new Request(limiter, "third", Priority.NORMAL, 1);
    assertThat(sent).containsExactly("first", "second").inOrder();

    first.response.set("done");
    assertThat(first.result.get()).isEqualTo("done");
    assertThat(sent).containsExactly("first", "second", "third").inOrder();
    third.response.set("third done");
    assertThat(third.result.get()).isEqualTo("third done");
  }

  @Test
  public void submit_failedRequest_freesItsPlace() throws Exception {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    new Request(limiter, "second", Priority.NORMAL, 1);
    first.response.setException(new IOException("failed"));

    var e = assertThrows(ExecutionException.class, first.result::get);
    assertThat(e).hasCauseThat().isInstanceOf(IOException.class);
    assertThat(sent).containsExactly("first", "second").inOrder();
  }

  @Test
  public void submit_sendThrows_failsAndFreesItsPlace() throws Exception {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    var throwing =
        limiter.<String>submit(
            Priority.NORMAL,
            1,
            () -> {
              throw new IOException("failed to send");
            });
    new Request(limiter, "next", Priority.NORMAL, 1);

    var e = assertThrows(ExecutionException.class, throwing::get);
    assertThat(e).hasCauseThat().hasMessageThat().isEqualTo("failed to send");
    assertThat(sent).containsExactly("next");
  }

  @Test
  public void submit_waitingHighPriority_sentBeforeNormalPriority() {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    var normal = new Request(limiter, "normal", Priority.NORMAL, 1);
    var high = new Request(limiter, "high", Priority.HIGH, 1);
    first.response.set("done");
    assertThat(sent).containsExactly("first", "high").inOrder();

    high.response.set("done");
    assertThat(sent).containsExactly("first", "high", "normal").inOrder();
    normal.response.set("done");
  }

  @Test
  public void submit_waitingManyRequests_holdBackLaterOnes() {
    var limiter = new RemoteRequestLimiter(2, directExecutor());

    var first = new Request(limiter, "first", Priority.HIGH, 1);
    // Counts as the limit of 2, so it waits for the first even though it asked for more.
    var many = new Request(limiter, "many", Priority.HIGH, 5);
    new Request(limiter, "single", Priority.HIGH, 1);
    assertThat(sent).containsExactly("first");

    first.response.set("done");
    assertThat(sent).containsExactly("first", "many").inOrder();
    many.response.set("done");
    assertThat(sent).containsExactly("first", "many", "single").inOrder();
  }

  @Test
  public void submit_lowPriority_takesAtMostHalfOfTheLimit() {
    var limiter = new RemoteRequestLimiter(4, directExecutor());

    var low = new Request(limiter, "low", Priority.LOW, 1);
    new Request(limiter, "second low", Priority.LOW, 1);
    new Request(limiter, "waiting low", Priority.LOW, 1);
    var normal = new Request(limiter, "normal", Priority.NORMAL, 1);
    new Request(limiter, "second normal", Priority.NORMAL, 1);
    assertThat(sent).containsExactly("low", "second low", "normal", "second normal").inOrder();

    normal.response.set("done");
    assertThat(sent).hasSize(4);
    low.response.set("done");
    assertThat(sent).contains("waiting low");
  }

  @Test
  public void submit_lowPriorityWithLimitOfOne_usesTheOnlyPlace() {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    var low = new Request(limiter, "low", Priority.LOW, 1);
    new Request(limiter, "high", Priority.HIGH, 1);
    assertThat(sent).containsExactly("low");

    low.response.set("done");
    assertThat(sent).containsExactly("low", "high").inOrder();
  }

  @Test
  public void submit_waitingLowPriority_sentAfterOtherPriorities() {
    var limiter = new RemoteRequestLimiter(2, directExecutor());

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    new Request(limiter, "second", Priority.NORMAL, 1);
    new Request(limiter, "low", Priority.LOW, 1);
    new Request(limiter, "normal", Priority.NORMAL, 1);
    first.response.set("done");
    assertThat(sent).containsExactly("first", "second", "normal").inOrder();
  }

  // A prefetch counts as the limit, which it couldn't take before slow uploads are done.
  @Test
  public void submit_manyRequestsWhileLowPriorityInFlight_doNotWaitForThem() {
    var limiter = new RemoteRequestLimiter(4, directExecutor());

    new Request(limiter, "low", Priority.LOW, 1);
    new Request(limiter, "second low", Priority.LOW, 1);
    new Request(limiter, "waiting low", Priority.LOW, 1);
    var prefetch = new Request(limiter, "prefetch", Priority.HIGH, 4);
    new Request(limiter, "lookup", Priority.NORMAL, 1);
    assertThat(sent).containsExactly("low", "second low", "prefetch").inOrder();

    prefetch.response.set("done");
    assertThat(sent).containsExactly("low", "second low", "prefetch", "lookup").inOrder();
  }

  @Test
  public void submit_manyRequestsWithoutLowPriorityInFlight_countAsTheLimit() {
    var limiter = new RemoteRequestLimiter(4, directExecutor());

    var prefetch = new Request(limiter, "prefetch", Priority.HIGH, 4);
    new Request(limiter, "lookup", Priority.NORMAL, 1);
    new Request(limiter, "low", Priority.LOW, 1);
    assertThat(sent).containsExactly("prefetch");

    prefetch.response.set("done");
    assertThat(sent).containsExactly("prefetch", "lookup", "low").inOrder();
  }

  @Test
  public void submit_sendThrowsError_failsAndFreesItsPlace() throws Exception {
    var queued = new ArrayList<Runnable>();
    var limiter = new RemoteRequestLimiter(1, queued::add);
    var error = new AssertionError("failed to send");

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    var throwing =
        limiter.<String>submit(
            Priority.NORMAL,
            1,
            () -> {
              throw error;
            });
    first.response.set("done");
    var thrown = assertThrows(AssertionError.class, () -> queued.remove(0).run());
    assertThat(thrown).isSameInstanceAs(error);

    var e = assertThrows(ExecutionException.class, throwing::get);
    assertThat(e).hasCauseThat().isSameInstanceAs(error);
    new Request(limiter, "next", Priority.NORMAL, 1);
    assertThat(sent).containsExactly("first", "next").inOrder();
  }

  @Test
  public void submit_sendThrowsErrorRightAway_throwsAndFreesItsPlace() {
    var limiter = new RemoteRequestLimiter(1, directExecutor());
    var error = new AssertionError("failed to send");

    var thrown =
        assertThrows(
            AssertionError.class,
            () ->
                limiter.<String>submit(
                    Priority.NORMAL,
                    1,
                    () -> {
                      throw error;
                    }));
    assertThat(thrown).isSameInstanceAs(error);

    new Request(limiter, "next", Priority.NORMAL, 1);
    assertThat(sent).containsExactly("next");
  }

  @Test
  public void submit_noRequests_sentRightAway() {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    new Request(limiter, "first", Priority.NORMAL, 1);
    new Request(limiter, "none", Priority.HIGH, 0);
    assertThat(sent).containsExactly("first", "none").inOrder();
  }

  @Test
  public void submit_zeroLimit_neverWaits() {
    var limiter = new RemoteRequestLimiter(0, directExecutor());

    for (int i = 0; i < 1000; i++) {
      new Request(limiter, "request" + i, Priority.NORMAL, 100);
    }
    assertThat(sent).hasSize(1000);
  }

  @Test
  public void submit_zeroLimit_lowPriorityNeverWaits() {
    var limiter = new RemoteRequestLimiter(0, directExecutor());

    for (int i = 0; i < 1000; i++) {
      new Request(limiter, "low" + i, Priority.LOW, 100);
    }
    new Request(limiter, "prefetch", Priority.HIGH, 1000);
    assertThat(sent).hasSize(1001);
  }

  @Test
  public void cancel_waiting_neverSentAndNextOneTakesItsPlace() {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    var cancelled = new Request(limiter, "cancelled", Priority.NORMAL, 1);
    var next = new Request(limiter, "next", Priority.NORMAL, 1);
    cancelled.result.cancel(true);
    assertThat(sent).containsExactly("first");

    first.response.set("done");
    assertThat(sent).containsExactly("first", "next").inOrder();
    next.response.set("done");
  }

  @Test
  public void cancel_waitingAtHeadOfQueue_sendsThoseBehindIt() {
    var limiter = new RemoteRequestLimiter(2, directExecutor());

    new Request(limiter, "first", Priority.NORMAL, 1);
    var many = new Request(limiter, "many", Priority.NORMAL, 2);
    new Request(limiter, "single", Priority.NORMAL, 1);
    assertThat(sent).containsExactly("first");

    many.result.cancel(true);
    assertThat(sent).containsExactly("first", "single").inOrder();
  }

  @Test
  public void cancel_sent_cancelsResponseAndFreesItsPlace() {
    var limiter = new RemoteRequestLimiter(1, directExecutor());

    var first = new Request(limiter, "first", Priority.NORMAL, 1);
    new Request(limiter, "next", Priority.NORMAL, 1);
    first.result.cancel(true);

    assertThat(first.response.isCancelled()).isTrue();
    assertThat(sent).containsExactly("first", "next").inOrder();
  }
}
