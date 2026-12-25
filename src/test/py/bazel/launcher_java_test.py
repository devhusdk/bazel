# Copyright 2026 The Bazel Authors. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
import os
from absl.testing import absltest
from src.test.py.bazel import launcher_test_base


class LauncherJavaTest(launcher_test_base.LauncherTestBase):

  def _buildJavaTargets(self, bazel_bin, binary_suffix):
    self.RunBazel(['build', '//foo'])
    main_binary = os.path.join(bazel_bin, 'foo/foo%s' % binary_suffix)
    self.assertTrue(os.path.isfile(main_binary))
    self.assertTrue(
        os.path.isdir(
            os.path.join(bazel_bin, 'foo/foo%s.runfiles' % binary_suffix)))

    if self.IsWindows():
      self.assertTrue(os.path.isfile(main_binary))
      self.AssertRunfilesManifestContains(
          os.path.join(
              bazel_bin, 'foo/foo%s.runfiles/MANIFEST' % binary_suffix
          ),
          '_main/bar/bar.txt',
      )
    else:
      self.assertTrue(
          os.path.islink(
              os.path.join(bazel_bin, 'foo/foo.runfiles/_main/bar/bar.txt')
          )
      )

    _, stdout, _ = self.RunProgram([main_binary])
    self.assertEqual(len(stdout), 4)
    self.assertEqual(stdout[0], 'hello java')
    if self.IsWindows():
      self.assertRegex(
          stdout[1], r'java_runfiles=.*foo\\foo%s.runfiles' % binary_suffix)
      self.assertEqual(stdout[2], 'runfiles_manifest_only=1')
      self.assertRegex(
          stdout[3], r'^runfiles_manifest_file=[a-zA-Z]:[/\\].*MANIFEST$')
    else:
      self.assertRegex(stdout[1], r'java_runfiles=.*/foo/foo.runfiles')
      self.assertEqual(stdout[2], 'runfiles_manifest_only=')
      self.assertRegex(stdout[3], r'^runfiles_manifest_file.*MANIFEST$')

  def testJavaBinaryLauncher(self):
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'java_binary(',
            '  name = "foo",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            '  data = ["//bar:bar.txt"],',
            ')',
        ],
    )
    self.ScratchFile('foo/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {'
        '    System.out.println("hello java");',
        '    System.out.println("java_runfiles=" + ',
        '        System.getenv("JAVA_RUNFILES"));',
        '    System.out.println("runfiles_manifest_only=" + ',
        '        System.getenv("RUNFILES_MANIFEST_ONLY"));',
        '    System.out.println("runfiles_manifest_file=" + ',
        '        System.getenv("RUNFILES_MANIFEST_FILE"));',
        '  }',
        '}',
    ])
    self.ScratchFile('bar/BUILD', ['exports_files(["bar.txt"])'])
    self.ScratchFile('bar/bar.txt', ['hello'])

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    bazel_bin = stdout[0]
    self._buildJavaTargets(bazel_bin, '.exe' if self.IsWindows() else '')

  def testJavaBinaryArgumentPassing(self):
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'java_binary(',
            '  name = "bin",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            ')',
        ],
    )
    self.ScratchFile('foo/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {'
        '    for (String arg : args) {',
        '      System.out.println(arg);',
        '    }'
        '  }',
        '}',
    ])

    self._buildAndCheckArgumentPassing('foo', 'bin')

  def testWindowsJavaExeLauncher(self):
    # Skip this test on non-Windows platforms
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'java_binary(',
            '  name = "foo",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            '  jvm_flags = ["--flag1", "--flag2"],',
            '  data = ["advice-1.jar", "advice-2.jar"],',
            ')',
        ],
    )
    self.ScratchFile('foo/advice-1.jar')
    self.ScratchFile('foo/advice-2.jar')
    self.ScratchFile('foo/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {',
        '    System.out.println("helloworld");',
        '  }',
        '}',
    ])

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    bazel_bin = stdout[0]

    self.RunBazel(['build', '//foo:foo'])

    binary = os.path.join(bazel_bin, 'foo', 'foo.exe')
    self.assertTrue(os.path.exists(binary))

    # Add this flag to make launcher print the command it generated instead of
    # launching the real program.
    print_cmd = '--print_launcher_command'

    _, stdout, _ = self.RunProgram([binary, '--debug', print_cmd])
    self.assertIn(
        '-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=5005',
        stdout)

    _, stdout, _ = self.RunProgram(
        [binary, '--debug', print_cmd],
        env_add={'DEFAULT_JVM_DEBUG_PORT': '12345'},
    )
    self.assertIn(
        '-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=12345',
        stdout)

    _, stdout, _ = self.RunProgram(
        [binary, '--debug=12345', print_cmd],
        env_add={
            'DEFAULT_JVM_DEBUG_SUSPEND': 'n',
            'PERSISTENT_TEST_RUNNER': 'true',
        },
    )
    self.assertIn(
        '-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=12345'
        ',quiet=y', stdout)

    _, stdout, _ = self.RunProgram([binary, '--main_advice=MyMain', print_cmd])
    self.assertIn('MyMain', stdout)

    _, stdout, _ = self.RunProgram([
        binary,
        '--main_advice_classpath=foo/advice-1.jar;foo/advice-2.jar',
        print_cmd,
    ])
    self.assertIn('-classpath', stdout)
    classpath = stdout[stdout.index('-classpath') + 1]
    self.assertIn('foo/advice-1.jar', classpath)
    self.assertIn('foo/advice-2.jar', classpath)

    _, stdout, _ = self.RunProgram(
        [binary, '--main_advice_classpath=C:\\foo\\bar', print_cmd]
    )
    self.assertIn('-classpath', stdout)
    classpath = stdout[stdout.index('-classpath') + 1]
    self.assertIn('C:\\foo\\bar', classpath)

    _, stdout, _ = self.RunProgram(
        [binary, '--jvm_flag="--some_path="./a b/c""', print_cmd]
    )
    self.assertIn('"--some_path=\\"./a b/c\\""', stdout)

    _, stdout, _ = self.RunProgram(
        [binary, '--jvm_flags="--path1=a --path2=b"', print_cmd]
    )
    self.assertIn('--path1=a', stdout)
    self.assertIn('--path2=b', stdout)

    _, stdout, _ = self.RunProgram(
        [binary, print_cmd], env_add={'JVM_FLAGS': '--foo --bar'}
    )
    self.assertIn('--flag1', stdout)
    self.assertIn('--flag2', stdout)
    self.assertIn('--foo', stdout)
    self.assertIn('--bar', stdout)

    exit_code, stdout, stderr = self.RunProgram(
        [binary, '--singlejar', print_cmd], allow_failure=True
    )
    self.AssertExitCode(exit_code, 1, stderr)
    self.assertIn('foo_deploy.jar does not exist', ''.join(stderr))
    self.RunBazel(['build', '//foo:foo_deploy.jar'])
    _, stdout, _ = self.RunProgram([binary, '--singlejar', print_cmd])
    self.assertIn('-classpath', stdout)
    classpath = stdout[stdout.index('-classpath') + 1]
    self.assertIn('foo_deploy.jar', classpath)

    _, stdout, _ = self.RunProgram([binary, '--print_javabin'])
    self.assertIn('local_jdk/bin/java.exe', ''.join(stdout))

    my_tmp_dir = self.ScratchDir('my/temp/dir')
    _, stdout, _ = self.RunProgram(
        [binary, print_cmd], env_add={'TEST_TMPDIR': my_tmp_dir}
    )
    self.assertIn('-Djava.io.tmpdir=%s' % my_tmp_dir, stdout)

    _, stdout, _ = self.RunProgram([binary, '--classpath_limit=0', print_cmd])
    self.assertIn('-classpath', stdout)
    classpath = stdout[stdout.index('-classpath') + 1]
    self.assertRegex(classpath, r'foo-[A-Za-z0-9]+-classpath.(jar|txt)$')

  def testWindowsJavaTestCoverage(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_library.bzl", "java_library")',
            'load("@rules_java//java:java_test.bzl", "java_test")',
            'java_library(',
            '  name = "lib",',
            '  srcs = ["Lib.java"],',
            ')',
            'java_test(',
            '  name = "foo_test",',
            '  srcs = ["Main.java"],',
            '  main_class = "foo.Main",',
            '  use_testrunner = False,',
            '  deps = [":lib"],',
            ')',
        ],
    )
    self.ScratchFile(
        'foo/Lib.java',
        [
            'package foo;',
            'public class Lib {',
            '  public static int add(int a, int b) {',
            '    return a + b;',
            '  }',
            '}',
        ],
    )
    self.ScratchFile(
        'foo/Main.java',
        [
            'package foo;',
            'public class Main {',
            '  public static void main(String[] args) {',
            '    if (Lib.add(1, 2) != 3) {',
            '      System.exit(1);',
            '    }',
            '  }',
            '}',
        ],
    )

    exit_code, stdout, stderr = self.RunBazel(
        ['coverage', '--test_output=errors', '//foo:foo_test'],
        allow_failure=True,
    )
    _, testlogs, _ = self.RunBazel(['info', 'bazel-testlogs'])
    coverage_dat = os.path.join(testlogs[0], 'foo', 'foo_test', 'coverage.dat')
    coverage = ''
    if os.path.exists(coverage_dat):
      with open(coverage_dat, 'r') as f:
        coverage = f.read()
    self.AssertExitCode(exit_code, 0, stderr, stdout)
    self.assertIn('SF:foo/Lib.java', coverage)
    self.assertIn('DA:4,1', coverage)

  def testWindowsJavaLauncherWithoutRunfilesTree(self):
    # With --nobuild_runfile_links only the runfiles manifest is built, so the
    # launcher must point the program at it rather than at the missing tree.
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'java_binary(',
            '  name = "foo",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            ')',
        ],
    )
    self.ScratchFile('foo/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {',
        '    for (String name : args) {',
        '      System.out.println(name + "=" + System.getenv(name));',
        '    }',
        '  }',
        '}',
    ])

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    foo = os.path.join(stdout[0], 'foo', 'foo.exe')
    self.RunBazel(
        ['build', '--enable_runfiles', '--nobuild_runfile_links', '//foo']
    )
    self.assertFalse(os.path.exists(foo + '.runfiles'))

    _, stdout, _ = self.RunProgram(
        [foo, 'RUNFILES_DIR', 'RUNFILES_MANIFEST_ONLY', 'RUNFILES_MANIFEST_FILE']
    )
    self.assertEqual(stdout[0], 'RUNFILES_DIR=null')
    self.assertEqual(stdout[1], 'RUNFILES_MANIFEST_ONLY=1')
    self.assertRegex(
        stdout[2],
        r'^RUNFILES_MANIFEST_FILE=[a-zA-Z]:[/\\].*foo\.exe\.runfiles_manifest$',
    )

  def testWindowsJavaLauncherNonAsciiClasspathInFlagfile(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'java_binary(',
            '  name = "foo",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            ')',
        ],
    )
    self.ScratchFile('foo/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {',
        '    System.out.println(Main.class.getResource("/extra.txt") != null);',
        '  }',
        '}',
    ])

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    foo = os.path.join(stdout[0], 'foo', 'foo.exe')
    self.RunBazel(['build', '//foo'])

    # The toolchain's java.exe uses the code page of the system. Bazel's own
    # uses UTF-8 if its manifest sets that. src/minimize_jdk.sh only patches the
    # manifest when Bazel is built on Windows.
    _, stdout, _ = self.RunProgram([foo, '--print_javabin'])
    java = stdout[0]
    _, stdout, _ = self.RunBazel(['info', 'java-home'])
    utf8_java = stdout[0].replace('\\', '/') + '/bin/java.exe'
    with open(utf8_java, 'rb') as f:
      has_utf8_java = b'>UTF-8</activeCodePage>' in f.read()
    with open(foo + '.runfiles_manifest', encoding='utf-8') as f:
      manifest = f.read()
    self.assertIn(' %s\n' % java, manifest)
    utf8_java_manifest = self.ScratchFile(
        'utf8_java_manifest', manifest.replace(java, utf8_java).splitlines()
    )

    # In code page 1252, the last one is similar to a quote.
    for name in [u'caf\u00e9', u'\u30bd', u'\uff02']:
      extra_dir = self.ScratchDir(name)
      self.ScratchFile(name + '/extra.txt')
      args = [
          foo,
          '--main_advice_classpath=' + extra_dir,
          '--classpath_limit=0',
      ]

      with self.subTest(name=name, java='UTF-8'):
        if not has_utf8_java:
          self.skipTest("Bazel's java.exe has no manifest that sets UTF-8")
        _, stdout, stderr = self.RunProgram(
            args,
            env_add={'RUNFILES_MANIFEST_FILE': utf8_java_manifest},
            allow_failure=True,
        )
        self.assertEqual(stdout, ['true'], stderr)

      with self.subTest(name=name, java='system code page'):
        exit_code, stdout, stderr = self.RunProgram(args, allow_failure=True)
        try:
          name.encode('mbcs')
        except UnicodeEncodeError:
          self.assertEqual(exit_code, 1, stderr)
          self.assertIn(
              "LAUNCHER ERROR: Java can't read the path", ''.join(stderr)
          )
        else:
          self.assertEqual(stdout, ['true'], stderr)


if __name__ == '__main__':
  absltest.main()
