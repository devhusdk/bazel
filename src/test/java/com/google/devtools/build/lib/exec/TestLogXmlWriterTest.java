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
package com.google.devtools.build.lib.exec;

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.util.StringEncoding.unicodeToInternal;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.devtools.build.lib.testutil.FoundationTestCase;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/** Tests for {@link TestLogXmlWriter}. */
@RunWith(TestParameterInjector.class)
public final class TestLogXmlWriterTest extends FoundationTestCase {

  @Test
  public void passedTest() throws Exception {
    assertThat(write("first\n\nlast\n\n".getBytes(UTF_8), "pkg/test", 3, 0))
        .isEqualTo(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuites>
              <testsuite name="pkg/test" tests="1" failures="0" errors="0">
                <testcase name="pkg/test" classname="" status="run" duration="3" time="3"></testcase>
                  <system-out>
            Generated test.log (if the file is not UTF-8, then this may be unreadable):
            <![CDATA[first

            last]]>
                  </system-out>
                </testsuite>
            </testsuites>
            """);
  }

  @Test
  public void failedTest() throws Exception {
    Element suites = parse(write(new byte[0], "pkg/test", 0, 7)).getDocumentElement();

    assertThat(((Element) suites.getElementsByTagName("testsuite").item(0)).getAttribute("errors"))
        .isEqualTo("1");
    assertThat(((Element) suites.getElementsByTagName("error").item(0)).getAttribute("message"))
        .isEqualTo("exited with error code 7");
  }

  @Test
  public void testNameWithSpecialCharacters() throws Exception {
    String name = "pkg/<\"é\" & 'b'>";

    Document document = parse(write(new byte[0], unicodeToInternal(name), 0, 0));

    assertThat(
            ((Element) document.getElementsByTagName("testcase").item(0)).getAttribute("name"))
        .isEqualTo(name);
  }

  @Test
  public void logWithCdataEnd() throws Exception {
    assertThat(parsedLog("a]]>b]]]>c]]\n>d]>]]>".getBytes(UTF_8)))
        .isEqualTo("a]]>b]]]>c]]\n>d]>]]>");
    assertThat(parsedLog("a]\n\n]]\n".getBytes(UTF_8))).isEqualTo("a]\n\n]]");
  }

  @Test
  public void cdataEndIsWrittenLikeTheTestWrapperDoes() throws Exception {
    assertThat(write("a]]>b]]]>".getBytes(UTF_8), "pkg/test", 0, 0))
        .contains("<![CDATA[a]]>]]<![CDATA[>b]]]>]]<![CDATA[>]]>");
  }

  @Test
  public void logWithValidCharacters() throws Exception {
    String log = "\n\ttab, é, ꠰, \uE000, \uFFFD and 😀";

    assertThat(parsedLog(log.getBytes(UTF_8))).isEqualTo(log);
  }

  @Test
  public void logWithControlCharacters() throws Exception {
    assertThat(parsedLog("\0a\u0001b\u001B[31m\uFFFE\uFFFF".getBytes(UTF_8)))
        .isEqualTo("?a?b?[31m??");
  }

  @Test
  public void logWithInvalidUtf8() throws Exception {
    assertThat(parsedLog("a\u00C0\u00C0b\u00FFc\u00E9".getBytes(ISO_8859_1))).isEqualTo("a??b?c?");
  }

  @Test
  public void largeLog() throws Exception {
    // The length of a repetition is odd, so each part of it ends up at the end of a buffer.
    String log = "é ]]> 😀\n\n".repeat(1 << 20) + "end";

    assertThat(parsedLog(log.getBytes(UTF_8)).equals(log)).isTrue();
  }

  @Test
  public void interruptStopsReadingTheLog() throws Exception {
    int interruptedAt = 1 << 20;
    AtomicInteger bytesRead = new AtomicInteger();
    InputStream endlessLog =
        new InputStream() {
          @Override
          public int read() throws IOException {
            int position = bytesRead.incrementAndGet();
            if (position == interruptedAt) {
              Thread.currentThread().interrupt();
            }
            if (position > 2 * interruptedAt) {
              throw new IOException("still reading after the interrupt");
            }
            return 'x';
          }
        };
    FileSystem fileSystem =
        new InMemoryFileSystem(DigestHashFunction.SHA256) {
          @Override
          public InputStream getInputStream(PathFragment path) {
            return endlessLog;
          }
        };

    assertThrows(
        InterruptedException.class,
        () ->
            TestLogXmlWriter.write(
                fileSystem.getPath("/test.log"),
                fileSystem.getPath("/test.xml"),
                "pkg/test",
                /* durationInSeconds= */ 0,
                /* exitCode= */ 0));
  }

  /** Returns the log that an XML parser reads from the test.xml. */
  private String parsedLog(byte[] log) throws Exception {
    String text =
        parse(write(log, "pkg/test", 0, 0))
            .getElementsByTagName("system-out")
            .item(0)
            .getTextContent();
    String start = "may be unreadable):\n";
    String end = "\n      ";
    assertThat(text).contains(start);
    assertThat(text).endsWith(end);
    return text.substring(text.indexOf(start) + start.length(), text.length() - end.length());
  }

  private String write(byte[] log, String testName, int durationInSeconds, int exitCode)
      throws Exception {
    Path testLog = scratch.resolve("/test.log");
    FileSystemUtils.writeContent(testLog, log);
    Path testXml = scratch.resolve("/test.xml");
    TestLogXmlWriter.write(testLog, testXml, testName, durationInSeconds, exitCode);
    return FileSystemUtils.readContent(testXml, UTF_8);
  }

  private static Document parse(String xml) throws Exception {
    try (InputStream in = new ByteArrayInputStream(xml.getBytes(UTF_8))) {
      return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
    }
  }
}
