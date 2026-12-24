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
package com.google.devtools.build.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.concurrent.NamedForkJoinPool;
import com.google.devtools.build.lib.events.NullEventHandler;
import com.google.devtools.build.skyframe.GraphTester.StringValue;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link WorkerSkyKeyComputeState}. */
@RunWith(JUnit4.class)
public final class WorkerSkyKeyComputeStateTest {

  private final Environment env = mock(Environment.class);

  @Test
  public void startOrContinueWork_whileHostThreadWaits_poolRunsOtherTasks() throws Exception {
    try (ForkJoinPool pool = NamedForkJoinPool.newBlockingPool("test", /* parallelism= */ 1)) {
      var otherTaskRan = new AtomicBoolean();
      ForkJoinTask<String> hostTask =
          pool.submit(
              () -> {
                Thread hostThread = Thread.currentThread();
                var unused = pool.submit(() -> otherTaskRan.set(true));
                try (var state = new WorkerSkyKeyComputeState<String>()) {
                  return state.startOrContinueWork(
                      env,
                      "worker",
                      workerEnv -> {
                        while (!otherTaskRan.get()) {
                          // The pool adds a thread before the host thread starts to wait. If it
                          // didn't, the other task could never run, so fail instead of hanging.
                          if (hostThread.getState() == Thread.State.WAITING
                              && pool.getPoolSize() == 1) {
                            throw new IllegalStateException("the only pool thread is waiting");
                          }
                          Thread.onSpinWait();
                        }
                        return "done";
                      });
                }
              });

      assertThat(hostTask.get()).isEqualTo("done");
    }
  }

  @Test
  public void startOrContinueWork_hostThreadInterruptedWhileWaiting_throws() throws Exception {
    try (ForkJoinPool pool = NamedForkJoinPool.newBlockingPool("test", /* parallelism= */ 1)) {
      var hostThread = new AtomicReference<Thread>();
      var workerRunning = new CountDownLatch(1);
      var workerInterrupted = new AtomicBoolean();
      ForkJoinTask<InterruptedException> hostTask =
          pool.submit(
              () -> {
                hostThread.set(Thread.currentThread());
                try (var state = new WorkerSkyKeyComputeState<String>()) {
                  return assertThrows(
                      InterruptedException.class,
                      () ->
                          state.startOrContinueWork(
                              env,
                              "worker",
                              workerEnv -> {
                                workerRunning.countDown();
                                try {
                                  new CountDownLatch(1).await();
                                } catch (InterruptedException e) {
                                  workerInterrupted.set(true);
                                  throw e;
                                }
                                return "not reached";
                              }));
                }
              });

      workerRunning.await();
      hostThread.get().interrupt();

      assertThat(hostTask.get()).isNotNull();
      // Closing the state stops the worker and waits for it.
      assertThat(workerInterrupted.get()).isTrue();
    }
  }

  /** Evaluations without an executor of their own, such as the ones of {@code bazel fetch}. */
  @Test
  public void evaluate_whileHostThreadWaits_evaluatesOtherKeys() throws Exception {
    // Each worker ends only when both keys are being evaluated, so their order doesn't matter.
    var notEvaluatedYet = new CountDownLatch(2);
    SkyFunction function =
        (key, functionEnv) -> {
          Thread hostThread = Thread.currentThread();
          ForkJoinPool pool = ForkJoinTask.getPool();
          notEvaluatedYet.countDown();
          try {
            return functionEnv
                .getState(WorkerSkyKeyComputeState<SkyValue>::new)
                .startOrContinueWork(
                    functionEnv,
                    "worker",
                    workerEnv -> {
                      while (notEvaluatedYet.getCount() > 0) {
                        // As above, fail instead of hanging.
                        if (hostThread.getState() == Thread.State.WAITING
                            && pool.getPoolSize() == 1) {
                          throw new IllegalStateException("the only pool thread is waiting");
                        }
                        Thread.onSpinWait();
                      }
                      return new StringValue("done");
                    });
          } catch (ExecutionException e) {
            throw new IllegalStateException(e);
          }
        };
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(GraphTester.NODE_TYPE, function), new SequencedRecordingDifferencer());

    EvaluationResult<StringValue> result =
        evaluate(
            evaluator, /* parallelism= */ 1, GraphTester.skyKey("a"), GraphTester.skyKey("b"));

    assertThat(result.hasError()).isFalse();
    assertThat(result.values()).hasSize(2);
  }

  /** One command can evaluate with very different parallelisms, for example {@code bazel query}. */
  @Test
  public void callWithoutHostThread_hasOnePermitPerThreadOfTheRunningEvaluation()
      throws Exception {
    SkyFunction function =
        (key, functionEnv) -> {
          Semaphore permits = NamedForkJoinPool.getCurrentPoolPermits();
          try {
            return functionEnv
                .getState(WorkerSkyKeyComputeState<SkyValue>::new)
                .startOrContinueWork(
                    functionEnv,
                    "worker",
                    workerEnv -> {
                      int before = permits.availablePermits();
                      int during;
                      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                        during =
                            WorkerSkyKeyComputeState.callWithoutHostThread(
                                workerEnv, executor, permits::availablePermits);
                      }
                      int after = permits.availablePermits();
                      return new StringValue(before + " " + during + " " + after);
                    });
          } catch (ExecutionException e) {
            throw new IllegalStateException(e);
          }
        };
    var evaluator =
        new InMemoryMemoizingEvaluator(
            ImmutableMap.of(GraphTester.NODE_TYPE, function), new SequencedRecordingDifferencer());

    SkyKey a = GraphTester.skyKey("a");
    assertThat(evaluate(evaluator, /* parallelism= */ 1, a).get(a))
        .isEqualTo(new StringValue("1 0 1"));
    SkyKey b = GraphTester.skyKey("b");
    assertThat(evaluate(evaluator, /* parallelism= */ 3, b).get(b))
        .isEqualTo(new StringValue("3 2 3"));
  }

  private static EvaluationResult<StringValue> evaluate(
      MemoizingEvaluator evaluator, int parallelism, SkyKey... keys) throws InterruptedException {
    return evaluator.evaluate(
        ImmutableList.copyOf(keys),
        EvaluationContext.newBuilder()
            .setKeepGoing(false)
            .setParallelism(parallelism)
            .setEventHandler(NullEventHandler.INSTANCE)
            .build());
  }
}
