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
package com.google.devtools.build.lib.remote.util;

import build.bazel.remote.execution.v2.Digest;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileStatus;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SyscallCache;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A {@link DigestUtil} that holds every digest of a file read from the file system until {@link
 * #release} is called, like a slow disk.
 */
public final class BlockingDigestUtil extends DigestUtil {
  private final Semaphore entered = new Semaphore(0);
  private final CountDownLatch released = new CountDownLatch(1);

  public BlockingDigestUtil() {
    super(SyscallCache.NO_CACHE, DigestHashFunction.SHA256);
  }

  /** Waits until the given number of digests are being held, but fails after a minute. */
  public void awaitHeld(int count) throws InterruptedException {
    if (!entered.tryAcquire(count, 1, TimeUnit.MINUTES)) {
      throw new AssertionError(
          "%d of %d digests are being held".formatted(entered.availablePermits(), count));
    }
    entered.release(count);
  }

  /** Lets all held and future digests complete. */
  public void release() {
    released.countDown();
  }

  @Override
  public Digest compute(PathFragment digestCacheKey, Path path, FileStatus status)
      throws IOException {
    entered.release();
    try {
      released.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException();
    }
    return super.compute(digestCacheKey, path, status);
  }
}
