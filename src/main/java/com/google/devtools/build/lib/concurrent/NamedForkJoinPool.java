// Copyright 2016 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.concurrent;

import java.lang.Thread.UncaughtExceptionHandler;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;

/** A {@link ForkJoinPool} with support for thread naming. */
public class NamedForkJoinPool extends ForkJoinPool {

  private final Semaphore permits;

  /**
   * Creates a new NamedForkJoinPool.
   *
   * @param name A string identifying the pool. This string must not contain any formatting
   *     parameters.
   * @param numThreads The maximum number of threads to create, see {@link ForkJoinPool}.
   */
  public static NamedForkJoinPool newNamedPool(String name, int numThreads) {
    return newNamedPool(name, numThreads, null);
  }

  /**
   * Creates a new NamedForkJoinPool with an explicit uncaught exception handler.
   *
   * @param name A string identifying the pool. This string must not contain any formatting
   *     parameters.
   * @param numThreads The maximum number of threads to create, see {@link ForkJoinPool}.
   * @param uncaughtExceptionHandler The handler for uncaught exceptions in worker threads.
   */
  public static NamedForkJoinPool newNamedPool(
      String name, int numThreads, @Nullable UncaughtExceptionHandler uncaughtExceptionHandler) {
    return new NamedForkJoinPool(name, numThreads, uncaughtExceptionHandler);
  }

  /**
   * A named pool with one spare per worker for managed waits during analysis.
   *
   * <p>A spare that was added for a wait keeps running tasks after the wait ends, until it finds
   * none. So up to {@code 2 * parallelism} threads can be busy.
   */
  public static NamedForkJoinPool newBlockingPool(String name, int parallelism) {
    return new BlockingPool(name, parallelism);
  }

  private static final class BlockingPool extends NamedForkJoinPool {
    BlockingPool(String name, int parallelism) {
      super(name, parallelism, /* maximumPoolSize= */ Math.min(32767, parallelism * 2));
    }
  }

  /** Acquires a permit, compensating for the wait only on a pool with bounded spares. */
  public static void acquire(Semaphore signal) throws InterruptedException {
    if (ForkJoinTask.getPool() instanceof BlockingPool) {
      ForkJoinPool.managedBlock(new SemaphoreBlocker(signal));
    } else {
      signal.acquire();
    }
  }

  private static final class SemaphoreBlocker implements ForkJoinPool.ManagedBlocker {
    private final Semaphore signal;
    private boolean acquired;

    SemaphoreBlocker(Semaphore signal) {
      this.signal = signal;
    }

    @Override
    public boolean isReleasable() {
      if (!acquired && !Thread.currentThread().isInterrupted()) {
        acquired = signal.tryAcquire();
      }
      return acquired;
    }

    @Override
    public boolean block() throws InterruptedException {
      if (!acquired) {
        signal.acquire();
        acquired = true;
      }
      return true;
    }
  }

  /**
   * Returns the permits of the pool that the current thread belongs to, or null if it belongs to no
   * {@link NamedForkJoinPool}. There are as many as the pool has threads, not
   * counting spares.
   *
   * <p>They are for blocking work that tasks move off the pool to free their threads. With one
   * permit each, no more of it runs at once than if it had stayed on a pool without spares.
   */
  @Nullable
  public static Semaphore getCurrentPoolPermits() {
    return ForkJoinTask.getPool() instanceof NamedForkJoinPool pool ? pool.permits : null;
  }

  private NamedForkJoinPool(
      String name, int poolSize, @Nullable UncaughtExceptionHandler uncaughtExceptionHandler) {
    super(
        poolSize,
        new NamedForkJoinWorkerThreadFactory(name + "-%s"),
        uncaughtExceptionHandler,
        /* asyncMode= */ false);
    this.permits = new Semaphore(poolSize);
  }

  /** Creates a pool that adds threads for managed waits, up to {@code maximumPoolSize} in total. */
  private NamedForkJoinPool(String name, int poolSize, int maximumPoolSize) {
    super(
        poolSize,
        new NamedForkJoinWorkerThreadFactory(name + "-%s"),
        /* handler= */ null,
        /* asyncMode= */ false,
        /* corePoolSize= */ poolSize,
        maximumPoolSize,
        /* minimumRunnable= */ poolSize,
        /* saturate= */ pool -> true,
        /* keepAliveTime= */ 60,
        TimeUnit.SECONDS);
    this.permits = new Semaphore(poolSize);
  }

  /** A {@link ForkJoinWorkerThread} named on construction. */
  private static class NamedForkJoinWorkerThread extends ForkJoinWorkerThread {

    public NamedForkJoinWorkerThread(ForkJoinPool forkJoinPool, String name) {
      super(forkJoinPool);
      this.setName(name);
    }
  }

  /**
   * A factory for {@link NamedForkJoinWorkerThread}s that names those threads using a
   * client-provided name format that consumes a thread index.
   */
  private static class NamedForkJoinWorkerThreadFactory implements ForkJoinWorkerThreadFactory {

    private final String nameFormat;
    private final AtomicLong nextUnusedThreadIndex = new AtomicLong(0L);

    NamedForkJoinWorkerThreadFactory(String nameFormat) {
      this.nameFormat = nameFormat;
    }

    @Override
    public ForkJoinWorkerThread newThread(ForkJoinPool forkJoinPool) {
      return new NamedForkJoinWorkerThread(
          forkJoinPool, String.format(nameFormat, nextUnusedThreadIndex.getAndIncrement()));
    }
  }
}
