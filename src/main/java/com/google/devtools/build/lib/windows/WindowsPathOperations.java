// Copyright 2017 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.windows;

import com.google.devtools.build.lib.jni.JniLoader;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Support functions for Windows short paths (eg. "C:/progra~1") */
public final class WindowsPathOperations {

  private WindowsPathOperations() {}

  static {
    JniLoader.loadJni();
  }

  // Properties of 8dot3 (DOS-style) short file names:
  // - they are at most 11 characters long
  // - they have a prefix (before "~") that is {1..6} characters long, may contain numbers, letters,
  //   "_", even "~", and maybe even more
  // - they have a "~" after the prefix
  // - have {1..6} numbers after "~" (according to [1] this is only one digit, but MSDN doesn't
  //   clarify this), the combined length up till this point is at most 8
  // - they have an optional "." afterwards, and another {0..3} more characters
  // - just because a path looks like a short name it isn't necessarily one; the user may create
  //   such names and they'd resolve to themselves
  // [1] https://en.wikipedia.org/wiki/8.3_filename#VFAT_and_Computer-generated_8.3_filenames
  //     bullet point (3) (on 2016-12-05)
  private static final Pattern PATTERN = Pattern.compile("^(.{1,6})~([0-9]{1,6})(\\..{0,3}){0,1}");

  /** Matches a single path segment for whether it could be a Windows short path. */
  public static boolean isShortPath(String segment) {
    Matcher m = PATTERN.matcher(segment);
    return segment.length() <= 12
        && m.matches()
        && m.groupCount() >= 2
        && (m.group(1).length() + m.group(2).length()) < 8; // the "~" makes it at most 8
  }

  private static final String NOT_8DOT3_CHARS = " +,;=\\[\\]";
  private static final Pattern VALID_8DOT3_NAME =
      Pattern.compile(
          "[\\p{ASCII}&&[^.%1$s]]{1,8}(\\.[\\p{ASCII}&&[^.%1$s]]{1,3})?"
              .formatted(NOT_8DOT3_CHARS));

  /**
   * Returns whether Windows could generate the given name as the short name of the given other file
   * in the same directory, in which case the two can't be told apart reliably.
   *
   * <p>A file whose own name is a valid 8dot3 name doesn't get another short name. The short name
   * of any other file starts with the first characters of its name, or with the first two followed
   * by a hash in hex if too many files share them, and ends with the first three characters of its
   * extension. This errs on the side of returning true where the exact name depends on the
   * system, such as for characters outside of ASCII.
   */
  public static boolean mayBeShortPathOf(String name, String other) {
    Matcher m = PATTERN.matcher(name);
    if (name.equals(other)
        || !isShortPath(name)
        || !m.matches()
        || VALID_8DOT3_NAME.matcher(other).matches()) {
      return false;
    }
    if (other.endsWith(".") || !other.chars().allMatch(c -> c < 0x80)) {
      return true;
    }
    String cleaned =
        other
            .toLowerCase(Locale.ROOT)
            .replace(" ", "")
            .replaceFirst("^\\.+", "")
            .replaceAll("[" + NOT_8DOT3_CHARS + "]", "_");
    int lastDot = cleaned.lastIndexOf('.');
    String base = (lastDot == -1 ? cleaned : cleaned.substring(0, lastDot)).replace(".", "");
    String extension = lastDot == -1 ? "" : cleaned.substring(lastDot + 1);
    extension = extension.substring(0, Math.min(3, extension.length()));

    String shortPrefix = m.group(1).toLowerCase(Locale.ROOT);
    String shortExtension =
        m.group(3) == null ? "" : m.group(3).substring(1).toLowerCase(Locale.ROOT);
    if (!shortExtension.equals(extension)) {
      return false;
    }
    String hashedPrefix = base.substring(0, Math.min(2, base.length()));
    return base.startsWith(shortPrefix)
        || (shortPrefix.startsWith(hashedPrefix)
            && shortPrefix.substring(hashedPrefix.length()).matches("[0-9a-f]+"));
  }

  /**
   * Returns the long path associated with the input `path`.
   *
   * <p>This method resolves all 8dot3 style components of the path and returns the long format. For
   * example, if the input is "C:/progra~1/micros~1" the result may be "C:\Program Files\Microsoft
   * Visual Studio 14.0". The returned path is Windows-style in that it uses backslashes, even if
   * the input uses forward slashes.
   *
   * <p>May return an UNC path if `path` or its resolution is sufficiently long.
   *
   * @throws IOException if the `path` is not found or some other I/O error occurs
   */
  public static String getLongPath(String path) throws IOException {
    String[] result = new String[] {null};
    String[] error = new String[] {null};
    if (nativeGetLongPath(asLongPath(path), result, error)) {
      return removeUncPrefixAndUseSlashes(result[0]);
    } else {
      throw new IOException(error[0]);
    }
  }

  /** Returns a Windows-style path suitable to pass to unicode WinAPI functions. */
  static String asLongPath(String path) {
    return !path.startsWith("\\\\?\\")
        ? ("\\\\?\\" + path.replace('/', '\\'))
        : path.replace('/', '\\');
  }

  private static boolean hasUncPrefix(String p) {
    return p.length() >= 4
        && p.charAt(0) == '\\'
        && (p.charAt(1) == '\\' || p.charAt(1) == '?')
        && p.charAt(2) == '?'
        && p.charAt(3) == '\\';
  }

  private static boolean isDrivePrefix(String p, int offset) {
    if (p.length() < offset + 3) {
      return false;
    }
    char c = p.charAt(offset);
    return ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))
        && p.charAt(offset + 1) == ':'
        && (p.charAt(offset + 2) == '\\' || p.charAt(offset + 2) == '/');
  }

  /** Removes a UNC prefix (if present) and converts backslashes to slashes. */
  static String removeUncPrefixAndUseSlashes(String p) {
    if (hasUncPrefix(p)) {
      p = p.substring(4);
    }
    return p.replace('\\', '/');
  }

  /**
   * Formats a raw Windows reparse target ({@code SubstituteName}) for symlink traversal: strips
   * {@code \??\} / {@code \\?\} only before drive letters ({@code C:\...}), rewrites {@code
   * \??\UNC\} / {@code \\?\UNC\} to {@code //}, preserves other rooted NT targets (such as {@code
   * \??\Volume{...}\...}) with a leading slash, and converts backslashes to slashes.
   */
  public static String formatSymlinkTarget(String p) {
    if (hasUncPrefix(p)) {
      if (isDrivePrefix(p, 4)) {
        p = p.substring(4);
      } else if (p.regionMatches(true, 4, "UNC\\", 0, 4)
          || p.regionMatches(true, 4, "UNC/", 0, 4)) {
        p = "//" + p.substring(8);
      }
    }
    return p.replace('\\', '/');
  }

  private static native boolean nativeGetLongPath(String path, String[] result, String[] error);
}
