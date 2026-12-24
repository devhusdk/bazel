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

package com.google.devtools.build.lib.shell;

import com.google.devtools.build.lib.unix.NativePosixPipe;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

/**
 * Reads the output of a process from a pipe, up to what was in the pipe when the process exited.
 *
 * <p>The stream of a {@link Process} only ends there if no thread is blocked in a read at that
 * time. Otherwise, the read stays blocked for as long as a child of the process has the pipe open.
 */
final class UntilExitInputStream extends InputStream {
  private final int fd;
  private final int writeFd;
  private final int wakeFd;

  private final Object wakeLock = new Object();

  /** The write end of a pipe that is only closed, which wakes up a thread that waits for data. */
  @GuardedBy("wakeLock")
  private int wakeWriteFd;

  private volatile boolean closing = false;

  @GuardedBy("this")
  private boolean closed = false;

  /** The number of bytes left until the end of the stream, or -1 if that isn't known yet. */
  @GuardedBy("this")
  private int remaining = -1;

  private UntilExitInputStream(int[] pipe, int[] wakePipe) {
    this.fd = pipe[0];
    this.writeFd = pipe[1];
    this.wakeFd = wakePipe[0];
    this.wakeWriteFd = wakePipe[1];
  }

  /**
   * Creates the pipe, or returns null if a process can't be started with it, because the system has
   * no {@code /dev/fd} for all file descriptors. That is so on some BSDs, for example.
   */
  @Nullable
  static UntilExitInputStream create() throws IOException {
    int[] pipe = NativePosixPipe.create();
    int[] wakePipe;
    try {
      wakePipe = NativePosixPipe.create();
    } catch (IOException e) {
      NativePosixPipe.close(pipe[0]);
      NativePosixPipe.close(pipe[1]);
      throw e;
    }
    UntilExitInputStream stream = new UntilExitInputStream(pipe, wakePipe);
    if (!stream.getWriteEnd().exists()) {
      stream.closeWriteEnd();
      stream.close();
      return null;
    }
    return stream;
  }

  /** The file to redirect the output of the process to. */
  File getWriteEnd() {
    return new File("/dev/fd/" + writeFd);
  }

  /** Must be called once the process has been started, or couldn't be. */
  void closeWriteEnd() throws IOException {
    NativePosixPipe.close(writeFd);
  }

  /** Must be called when the process has exited, so everything it wrote is in the pipe. */
  void processExited() {
    wake();
  }

  private void wake() {
    synchronized (wakeLock) {
      if (wakeWriteFd == -1) {
        return;
      }
      try {
        NativePosixPipe.close(wakeWriteFd);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
      wakeWriteFd = -1;
    }
  }

  @Override
  public int read() throws IOException {
    byte[] b = new byte[1];
    return read(b, 0, 1) == -1 ? -1 : b[0] & 0xff;
  }

  @Override
  public synchronized int read(byte[] b, int off, int len) throws IOException {
    Objects.checkFromIndexSize(off, len, b.length);
    checkOpen();
    if (len == 0) {
      return 0;
    }
    if (remaining == -1 && NativePosixPipe.poll(fd, wakeFd)) {
      checkOpen();
      // Children of the process may still write, but that is no longer its output.
      remaining = NativePosixPipe.available(fd);
    }
    if (remaining == 0) {
      return -1;
    }
    int count = NativePosixPipe.read(fd, b, off, remaining == -1 ? len : Math.min(len, remaining));
    if (count == 0) {
      return -1;
    }
    if (remaining != -1) {
      remaining -= count;
    }
    return count;
  }

  @Override
  public synchronized int available() throws IOException {
    checkOpen();
    return remaining == -1 ? NativePosixPipe.available(fd) : remaining;
  }

  private void checkOpen() throws IOException {
    if (closing) {
      throw new IOException("Stream closed");
    }
  }

  /** Closes the stream. If a thread is blocked in a read, that fails. */
  @Override
  public void close() throws IOException {
    closing = true;
    wake();
    synchronized (this) {
      if (!closed) {
        closed = true;
        NativePosixPipe.close(fd);
        NativePosixPipe.close(wakeFd);
      }
    }
  }
}
