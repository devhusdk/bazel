// Copyright 2015 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.bazel.repository.decompressor;

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.testutil.TestConstants.PRODUCT_NAME;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.bazel.repository.RepositoryFunctionException;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.runfiles.Runfiles;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link DecompressorValue}. */
@RunWith(JUnit4.class)
public class DecompressorValueTest {

  private final FileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);

  @Test
  public void testKnownFileExtensionsDoNotThrow() throws Exception {
    Path path = fs.getPath("/foo/.external-repositories/some-repo/bar.zip");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ZipDecompressor.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.jar");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ZipDecompressor.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.zip");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ZipDecompressor.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.nupkg");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ZipDecompressor.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.whl");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ZipDecompressor.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tar.gz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarGzFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tgz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarGzFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.gz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(GzFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tar.xz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarXzFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.txz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarXzFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.xz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(XzFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tar.zst");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarZstFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tzst");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarZstFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.zst");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ZstFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tar.bz2");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarBz2Function.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tbz");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarBz2Function.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.bz2");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(Bz2Function.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.ar");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ArFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.deb");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(ArFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.7z");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(SevenZDecompressor.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.br");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(BrFunction.class);
    path = fs.getPath("/foo/.external-repositories/some-repo/bar.baz.tar.br");
    assertThat(DecompressorValue.getDecompressor(path)).isInstanceOf(TarBrFunction.class);
  }

  @Test
  public void testUnknownFileExtensionsThrow() throws Exception {
    Path zipPath = fs.getPath("/foo/.external-repositories/some-repo/bar.baz");
    RepositoryFunctionException expected =
        assertThrows(
            RepositoryFunctionException.class, () -> DecompressorValue.getDecompressor(zipPath));
    assertThat(expected).hasMessageThat().contains("Expected a file with a .zip, .jar,");
  }

  @Test
  public void httpBzlDocumentation() throws IOException {
    // This test is specific to the Bazel runfiles structure and the open-source http.bzl.
    // Skip this test when running under Google's internal Blaze.
    assumeFalse(
        "Skipping httpBzlDocumentation test in Blaze environment.", PRODUCT_NAME.equals("blaze"));

    String filePath = Runfiles.create().rlocation("_main/tools/build_defs/repo/http.bzl");
    String contents = Files.readString(Paths.get(filePath), StandardCharsets.UTF_8);

    // Find where the archive formats variable is initialized and parse out.
    int startVarNameIndex = contents.indexOf("SUPPORTED_ARCHIVE_FORMATS =");
    int startBracket = contents.indexOf("[", startVarNameIndex);
    int endBracket = contents.indexOf("]", startBracket);
    String formats = contents.substring(startBracket + 1, endBracket);
    List<String> observedExtensions =
        Arrays.stream(formats.split(","))
            .map(String::strip)
            .filter(s -> s.contains("\""))
            .map(s -> s.substring(1, s.length() - 1))
            .toList();

    ImmutableList<String> expectedExtensions =
        DecompressorValue.allSupportedExtensions(/* prefix= */ "", /* suffix= */ "");
    if (!expectedExtensions.equals(observedExtensions)) {
      String copyPasteCode =
          "SUPPORTED_ARCHIVE_FORMATS = [\n"
              + String.join(
                  "\n",
                  DecompressorValue.allSupportedExtensions(
                      /* prefix= */ "    \"", /* suffix= */ "\","))
              + "\n]";

      fail(
          String.format(
              """
              Supported archive formats list is out-dated.

              Expected:
              \t%1$s
              Got:
              \t%2$s

              Copy-paste string to replace in http.bzl:

              %3$s
              """,
              expectedExtensions, observedExtensions, copyPasteCode));
    }
  }

  @Test
  public void getDecompressorByType() throws Exception {
    DecompressorValue.Decompressor decompressor = DecompressorValue.getDecompressor("zip");
    assertThat(decompressor).isInstanceOf(ZipDecompressor.class);

    decompressor = DecompressorValue.getDecompressor("deb");
    assertThat(decompressor).isInstanceOf(ArFunction.class);

    RepositoryFunctionException expected =
        assertThrows(
            RepositoryFunctionException.class, () -> DecompressorValue.getDecompressor("baz"));
    assertThat(expected).hasMessageThat().contains("No decompressor found for type baz");
    assertThat(expected).hasMessageThat().contains("Available types are: zip, jar");
  }

  /** Runs when an extraction opens its archive, on the thread that extracts. */
  private interface ExtractionHook {
    void run() throws IOException;
  }

  /** Returns a descriptor for an empty tar archive that runs the hook when it is extracted. */
  private static DecompressorDescriptor archiveWithHook(ExtractionHook hook) throws IOException {
    var fs =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) throws IOException {
            hook.run();
            return super.getInputStream(path);
          }
        };
    Path archive = fs.getPath("/archive.tar");
    archive.getOutputStream().close();
    return DecompressorDescriptor.builder()
        .setArchivePath(archive)
        .setDestinationPath(fs.getPath("/out"))
        .build();
  }

  private static <T> FutureTask<T> start(Thread.Builder builder, Callable<T> callable) {
    var task = new FutureTask<T>(callable);
    builder.start(task);
    return task;
  }

  @Test
  public void decompress_calledOnVirtualThread_extractsOnPlatformThread() throws Exception {
    var extractionThread = new AtomicReference<Thread>();
    DecompressorDescriptor descriptor =
        archiveWithHook(() -> extractionThread.set(Thread.currentThread()));

    Path result =
        start(Thread.ofVirtual(), () -> DecompressorValue.decompress(descriptor)).get();

    assertThat(result).isEqualTo(descriptor.destinationPath());
    // A virtual thread would keep its carrier thread for as long as it decompresses.
    assertThat(extractionThread.get().isVirtual()).isFalse();
  }

  @Test
  public void decompress_failure_isReportedToCaller() throws Exception {
    DecompressorDescriptor descriptor =
        archiveWithHook(
            () -> {
              throw new IOException("broken archive");
            });

    var e =
        assertThrows(
            RepositoryFunctionException.class, () -> DecompressorValue.decompress(descriptor));

    assertThat(e).hasMessageThat().contains("Error extracting /archive.tar to /: broken archive");
  }

  @Test
  public void decompress_interrupted_endsExtractionFirst() throws Exception {
    var extracting = new CountDownLatch(1);
    var extractionEnded = new AtomicBoolean();
    DecompressorDescriptor descriptor =
        archiveWithHook(
            () -> {
              extracting.countDown();
              try {
                new CountDownLatch(1).await();
              } catch (InterruptedException e) {
                extractionEnded.set(true);
                throw new ClosedByInterruptException();
              }
            });
    var endedBeforeReturn = new AtomicBoolean();
    var task =
        new FutureTask<Path>(
            () -> {
              try {
                return DecompressorValue.decompress(descriptor);
              } finally {
                endedBeforeReturn.set(extractionEnded.get());
              }
            });
    Thread caller = Thread.ofVirtual().start(task);

    extracting.await();
    caller.interrupt();

    var e = assertThrows(ExecutionException.class, task::get);
    assertThat(e).hasCauseThat().isInstanceOf(InterruptedException.class);
    assertThat(endedBeforeReturn.get()).isTrue();
  }

  @Test
  public void decompress_runsOneExtractionPerCpu() throws Exception {
    int cpus = Runtime.getRuntime().availableProcessors();
    // Only opens if that many extractions run at the same time.
    var barrier = new CyclicBarrier(cpus);
    var running = new AtomicInteger();
    var maxRunning = new AtomicInteger();
    DecompressorDescriptor descriptor =
        archiveWithHook(
            () -> {
              maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
              try {
                barrier.await();
              } catch (Exception e) {
                throw new IOException(e);
              } finally {
                running.decrementAndGet();
              }
            });

    var tasks = new ArrayList<FutureTask<Path>>();
    for (int i = 0; i < 2 * cpus; i++) {
      tasks.add(start(Thread.ofVirtual(), () -> DecompressorValue.decompress(descriptor)));
    }
    for (var task : tasks) {
      task.get();
    }

    assertThat(maxRunning.get()).isEqualTo(cpus);
  }
}
