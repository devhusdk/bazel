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

import static com.google.devtools.build.lib.util.StringEncoding.internalToUnicode;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.devtools.build.lib.vfs.Path;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.CodingErrorAction;

/** Writes the test.xml of a test that didn't write one itself, with the contents of its test.log. */
final class TestLogXmlWriter {
  private static final int CHARS_BETWEEN_INTERRUPT_CHECKS = 1 << 16;

  private TestLogXmlWriter() {}

  /**
   * Writes a test.xml with a single test case.
   *
   * @param testLog the log of the test. It may contain arbitrary bytes and is read as a stream,
   *     since it can be large.
   * @param testXml the file to write
   * @param testName the name of the test, as an internal string
   * @throws InterruptedException if the thread is interrupted, which can leave an incomplete file
   */
  static void write(
      Path testLog, Path testXml, String testName, int durationInSeconds, int exitCode)
      throws IOException, InterruptedException {
    String name = escapeAttribute(internalToUnicode(testName));
    try (Reader log =
            new BufferedReader(
                new InputStreamReader(
                    testLog.getInputStream(),
                    UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE)
                        .replaceWith("?")));
        Writer xml =
            new BufferedWriter(new OutputStreamWriter(testXml.getOutputStream(), UTF_8))) {
      xml.write(
          """
          <?xml version="1.0" encoding="UTF-8"?>
          <testsuites>
            <testsuite name="%s" tests="1" failures="0" errors="%d">
              <testcase name="%s" classname="" status="run" duration="%d" time="%d">%s</testcase>
                <system-out>
          Generated test.log (if the file is not UTF-8, then this may be unreadable):
          <![CDATA["""
              .formatted(
                  name,
                  exitCode == 0 ? 0 : 1,
                  name,
                  durationInSeconds,
                  durationInSeconds,
                  exitCode == 0
                      ? ""
                      : "<error message=\"exited with error code " + exitCode + "\"></error>"));
      copyToCdata(log, xml);
      xml.write(
          """
          ]]>
                </system-out>
              </testsuite>
          </testsuites>
          """);
    }
  }

  /** Copies text into a CDATA section, without the newlines at its end. */
  private static void copyToCdata(Reader in, Writer out)
      throws IOException, InterruptedException {
    int untilInterruptCheck = 0;
    int newlines = 0;
    int brackets = 0;
    int c;
    while ((c = in.read()) != -1) {
      if (untilInterruptCheck-- == 0) {
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
        untilInterruptCheck = CHARS_BETWEEN_INTERRUPT_CHECKS;
      }
      if (c == '\n') {
        newlines++;
        brackets = 0;
        continue;
      }
      for (; newlines > 0; newlines--) {
        out.write('\n');
      }
      if (c == '>' && brackets >= 2) {
        // "]]>" would end the section, so continue in a new one before the ">".
        out.write("]]><![CDATA[");
      }
      brackets = c == ']' ? brackets + 1 : 0;
      out.write(isAllowedInXml((char) c) ? c : '?');
    }
  }

  private static String escapeAttribute(String s) {
    StringBuilder result = new StringBuilder(s.length());
    for (char c : s.toCharArray()) {
      switch (c) {
        case '&' -> result.append("&amp;");
        case '<' -> result.append("&lt;");
        case '"' -> result.append("&quot;");
        default -> result.append(isAllowedInXml(c) ? c : '?');
      }
    }
    return result.toString();
  }

  /**
   * Returns whether XML 1.0 allows the character. Surrogates are allowed because decoding only
   * produces valid pairs of them.
   */
  private static boolean isAllowedInXml(char c) {
    return c >= ' ' ? c < '\uFFFE' : c == '\t' || c == '\n' || c == '\r';
  }
}
