// Copyright 2024 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.remote.disk;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.flogger.GoogleLogger;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.devtools.build.lib.remote.disk.DiskCacheGarbageCollector.CollectionPolicy;
import com.google.devtools.build.lib.remote.disk.DiskCacheGarbageCollector.CollectionStats;
import com.google.devtools.build.lib.remote.options.RemoteOptions;
import com.google.devtools.build.lib.server.IdleTask;
import com.google.devtools.build.lib.server.IdleTaskException;
import com.google.devtools.build.lib.vfs.Path;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.annotation.Nullable;

/** An {@link IdleTask} to run a {@link DiskCacheGarbageCollector}. */
public final class DiskCacheGarbageCollectorIdleTask implements IdleTask {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  private final String displayName;
  private final Duration delay;
  private final DiskCacheGarbageCollector gc;

  private static final ExecutorService executorService =
      Executors.newFixedThreadPool(
          Math.max(4, Runtime.getRuntime().availableProcessors()),
          new ThreadFactoryBuilder().setNameFormat("disk-cache-gc-%d").build());

  private DiskCacheGarbageCollectorIdleTask(
      String displayName, Duration delay, DiskCacheGarbageCollector gc) {
    this.displayName = displayName;
    this.delay = delay;
    this.gc = gc;
  }

  /**
   * Creates a new {@link DiskCacheGarbageCollectorIdleTask} according to the options.
   *
   * @param remoteOptions the remote options
   * @param workingDirectory the working directory
   * @param executorService the executor service to schedule I/O operations onto
   * @return the idle task, or null if garbage collection is disabled
   */
  @Nullable
  public static DiskCacheGarbageCollectorIdleTask create(
      RemoteOptions remoteOptions, Path workingDirectory) {
    if (remoteOptions.diskCache == null || remoteOptions.diskCache.isEmpty()) {
      return null;
    }
    return create(
        "Disk cache garbage collector",
        workingDirectory.getRelative(remoteOptions.diskCache),
        remoteOptions.diskCacheGcMaxSize,
        remoteOptions.diskCacheGcMaxAge,
        remoteOptions.diskCacheGcIdleDelay);
  }

  /**
   * Creates a new {@link DiskCacheGarbageCollectorIdleTask} for an arbitrary cache directory laid
   * out like the disk cache, i.e., one in which every file is an independent entry whose mtime is
   * updated on use.
   *
   * @param displayName the name of the idle task
   * @param root the root directory of the cache
   * @param maxSizeBytes the maximum total size in bytes, or zero for no size limit
   * @param maxAge the maximum age of cache entries, or zero for no age limit
   * @param delay the idle delay before garbage collection runs
   * @return the idle task, or null if garbage collection is disabled
   */
  @Nullable
  public static DiskCacheGarbageCollectorIdleTask create(
      String displayName, Path root, long maxSizeBytes, Duration maxAge, Duration delay) {
    Optional<Long> maxSizeBytesOpt =
        maxSizeBytes > 0 ? Optional.of(maxSizeBytes) : Optional.empty();
    Optional<Duration> maxAgeOpt = maxAge.isZero() ? Optional.empty() : Optional.of(maxAge);
    if (maxSizeBytesOpt.isEmpty() && maxAgeOpt.isEmpty()) {
      return null;
    }
    var policy = new CollectionPolicy(maxSizeBytesOpt, maxAgeOpt);
    var gc = new DiskCacheGarbageCollector(root, executorService, policy);
    return new DiskCacheGarbageCollectorIdleTask(displayName, delay, gc);
  }

  @Override
  public String displayName() {
    return displayName;
  }

  @VisibleForTesting
  public DiskCacheGarbageCollector getGarbageCollector() {
    return gc;
  }

  @Override
  public Duration delay() {
    return delay;
  }

  @Override
  public void run() throws IdleTaskException, InterruptedException {
    try {
      CollectionStats stats = gc.run();
      logger.atInfo().log("%s", stats.displayString());
    } catch (IOException e) {
      throw new IdleTaskException(e);
    }
  }
}
