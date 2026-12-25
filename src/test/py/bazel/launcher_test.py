# pylint: disable=g-bad-file-header
# Copyright 2017 The Bazel Authors. All rights reserved.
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
import string
import xml.etree.ElementTree
from absl.testing import absltest
from src.test.py.bazel import launcher_test_base

# pylint: disable=g-import-not-at-top
if os.name == 'nt':
  import ctypes
  from ctypes import wintypes

  kernel32 = ctypes.WinDLL('kernel32')
  _GetShortPathNameW = kernel32.GetShortPathNameW
  _GetShortPathNameW.argtypes = [
      wintypes.LPCWSTR,
      wintypes.LPWSTR,
      wintypes.DWORD,
  ]
  _GetShortPathNameW.restype = wintypes.DWORD

  def _get_short_path_name(long_name):
    # Gets the short path name of a given long path.
    # http://stackoverflow.com/a/23598461/200291

    output_buf_size = len(long_name)
    while True:
      output_buf = ctypes.create_unicode_buffer(output_buf_size)
      needed = _GetShortPathNameW(long_name, output_buf, output_buf_size)
      if needed == 0:
        raise ctypes.WinError()
      elif output_buf_size >= needed:
        return output_buf.value
      else:
        output_buf_size = needed

  _LoadLibraryExW = kernel32.LoadLibraryExW
  _LoadLibraryExW.argtypes = [wintypes.LPCWSTR, ctypes.c_void_p, wintypes.DWORD]
  _LoadLibraryExW.restype = ctypes.c_void_p

  _FindResourceW = kernel32.FindResourceW
  _FindResourceW.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p]
  _FindResourceW.restype = ctypes.c_void_p

  _LoadResource = kernel32.LoadResource
  _LoadResource.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
  _LoadResource.restype = ctypes.c_void_p

  _SizeofResource = kernel32.SizeofResource
  _SizeofResource.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
  _SizeofResource.restype = wintypes.DWORD

  _LockResource = kernel32.LockResource
  _LockResource.argtypes = [ctypes.c_void_p]
  _LockResource.restype = ctypes.c_void_p

  _FreeLibrary = kernel32.FreeLibrary
  _FreeLibrary.argtypes = [ctypes.c_void_p]
  _FreeLibrary.restype = wintypes.BOOL

  def _get_exe_manifest(exe_path):
    """Returns the RT_MANIFEST XML embedded in a Windows PE binary."""
    if not (
        module := _LoadLibraryExW(exe_path, None, 0x2)
    ):  # LOAD_LIBRARY_AS_DATAFILE
      raise ctypes.WinError()
    try:
      if not (info := _FindResourceW(module, 1, 24)):  # id=1, RT_MANIFEST=24
        raise ctypes.WinError()
      if not (
          data := _LoadResource(module, info)
      ):  # "there is no need to free the resource"
        raise ctypes.WinError()
      resource = _LockResource(data)  # "there is no way to unlock a resource"
      size = _SizeofResource(module, info)
      return ctypes.string_at(resource, size).decode()
    finally:
      _FreeLibrary(module)


class LauncherTest(launcher_test_base.LauncherTestBase):

  def testWindowsNativeLauncherInNonEnglishPath(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.AddBazelDep('rules_python')
    self.AddBazelDep('rules_shell')
    self.ScratchFile(
        'bin/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'load("@rules_shell//shell:sh_binary.bzl", "sh_binary")',
            'java_binary(',
            '  name = "bin_java",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            ')',
            'sh_binary(',
            '  name = "bin_sh",',
            '  srcs = ["main.sh"],',
            ')',
        ],
    )
    self.ScratchFile('bin/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {'
        '    System.out.println("helloworld");',
        '  }',
        '}',
    ])
    self.ScratchFile('bin/main.sh', [
        'echo "helloworld"',
    ])

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    bazel_bin = stdout[0]

    self.RunBazel(['build', '//bin/...'])

    for f in [
        'bin_java.exe',
        'bin_java.exe.runfiles_manifest',
        'bin_sh.exe',
        'bin_sh',
        'bin_sh.exe.runfiles_manifest',
    ]:
      self.CopyFile(os.path.join(bazel_bin, 'bin', f),
                    os.path.join(u'./\u6d4b\u8bd5', f))

    unicode_binary_path = u'./\u6d4b\u8bd5/bin_java.exe'
    _, stdout, _ = self.RunProgram([unicode_binary_path])
    self.assertEqual('helloworld', ''.join(stdout))

    unicode_binary_path = u'./\u6d4b\u8bd5/bin_sh.exe'
    _, stdout, _ = self.RunProgram([unicode_binary_path])
    self.assertEqual('helloworld', ''.join(stdout))

  def testWindowsNativeLauncherInLongPath(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.AddBazelDep('rules_python')
    self.AddBazelDep('rules_shell')
    self.ScratchFile(
        'bin/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'load("@rules_shell//shell:sh_binary.bzl", "sh_binary")',
            'load("@rules_python//python:py_binary.bzl", "py_binary")',
            'java_binary(',
            '  name = "not_short_bin_java",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            ')',
            'sh_binary(',
            '  name = "not_short_bin_sh",',
            '  srcs = ["main.sh"],',
            ')',
            'py_binary(',
            '  name = "not_short_bin_py",',
            '  srcs = ["not_short_bin_py.py"],',
            ')',
        ],
    )
    self.ScratchFile('bin/Main.java', [
        'public class Main {',
        '  public static void main(String[] args) {'
        '    System.out.println("helloworld");',
        '  }',
        '}',
    ])
    self.ScratchFile('bin/main.sh', [
        'echo "helloworld"',
    ])
    self.ScratchFile(
        'bin/not_short_bin_py.py',
        [
            'print("helloworld")',
        ],
    )

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    bazel_bin = stdout[0]

    exit_code, _, stderr = self.RunBazel(['build', '//bin/...'])
    self.AssertExitCode(exit_code, 0, stderr)
    py_bin_dir = os.path.dirname(
        self.GetTargetExecutable('//bin:not_short_bin_py')
    )

    # Create a directory with a path longer than 260
    long_dir_path = './' + '/'.join(
        [(c * 8 + '.' + c * 3) for c in string.ascii_lowercase])

    # The 'not_short_' prefix ensures that the basenames are not already 8.3
    # short paths. Due to the long directory path, the basename will thus be
    # replaced with a short path such as "not_sh~1.exe" below.
    files_to_copy = [
        (os.path.join(bazel_bin, 'bin', f), f)
        for f in [
            'not_short_bin_java.exe',
            'not_short_bin_java.exe.runfiles_manifest',
            'not_short_bin_sh.exe',
            'not_short_bin_sh',
            'not_short_bin_sh.exe.runfiles_manifest',
        ]
    ]
    files_to_copy.extend([
        (os.path.join(py_bin_dir, f), f)
        for f in [
            'not_short_bin_py.exe',
            'not_short_bin_py.zip',
            'not_short_bin_py.exe.runfiles_manifest',
        ]
    ])
    for source, filename in files_to_copy:
      self.CopyFile(source, os.path.join(long_dir_path, filename))

    long_binary_path = os.path.abspath(
        long_dir_path + '/not_short_bin_java.exe'
    )
    # subprocess doesn't support long path without shell=True
    _, stdout, _ = self.RunProgram([long_binary_path], shell=True)
    self.assertEqual('helloworld', ''.join(stdout))
    # Make sure we can launch the binary with a shortened Windows 8dot3 path
    short_binary_path = _get_short_path_name(long_binary_path)
    self.assertIn('~', os.path.basename(short_binary_path))
    _, stdout, _ = self.RunProgram([short_binary_path], shell=True)
    self.assertEqual('helloworld', ''.join(stdout))

    long_binary_path = os.path.abspath(long_dir_path + '/not_short_bin_sh.exe')
    # subprocess doesn't support long path without shell=True
    _, stdout, _ = self.RunProgram([long_binary_path], shell=True)
    self.assertEqual('helloworld', ''.join(stdout))
    # Make sure we can launch the binary with a shortened Windows 8dot3 path
    short_binary_path = _get_short_path_name(long_binary_path)
    self.assertIn('~', os.path.basename(short_binary_path))
    _, stdout, _ = self.RunProgram([short_binary_path], shell=True)
    self.assertEqual('helloworld', ''.join(stdout))

    long_binary_path = os.path.abspath(long_dir_path + '/not_short_bin_py.exe')
    # subprocess doesn't support long path without shell=True
    _, stdout, _ = self.RunProgram([long_binary_path], shell=True)
    self.assertEqual('helloworld', ''.join(stdout))
    # Make sure we can launch the binary with a shortened Windows 8dot3 path
    short_binary_path = _get_short_path_name(long_binary_path)
    self.assertIn('~', os.path.basename(short_binary_path))
    _, stdout, _ = self.RunProgram([short_binary_path], shell=True)
    self.assertEqual('helloworld', ''.join(stdout))

  def testWindowsNativeLauncherInvalidArgv0(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_java')
    self.AddBazelDep('rules_python')
    self.AddBazelDep('rules_shell')
    self.ScratchFile(
        'bin/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'load("@rules_shell//shell:sh_binary.bzl", "sh_binary")',
            'load("@rules_python//python:py_binary.bzl", "py_binary")',
            'java_binary(',
            '  name = "bin_java",',
            '  srcs = ["Main.java"],',
            '  main_class = "Main",',
            ')',
            'sh_binary(',
            '  name = "bin_sh",',
            '  srcs = ["main.sh"],',
            ')',
            'py_binary(',
            '  name = "bin_py",',
            '  srcs = ["bin_py.py"],',
            ')',
        ],
    )
    self.ScratchFile(
        'bin/Main.java',
        [
            'public class Main {',
            (
                '  public static void main(String[] args) {'
                '    System.out.println("helloworld");'
            ),
            '  }',
            '}',
        ],
    )
    self.ScratchFile(
        'bin/main.sh',
        [
            'echo "helloworld"',
        ],
    )
    self.ScratchFile(
        'bin/bin_py.py',
        [
            'print("helloworld")',
        ],
    )

    _, stdout, _ = self.RunBazel(['info', 'bazel-bin'])
    bazel_bin = stdout[0]

    self.RunBazel(['build', '//bin/...'])
    py_binary = self.GetTargetExecutable('//bin:bin_py')

    _, stdout, _ = self.RunProgram(
        ['C:\\Invalid'],
        executable=os.path.join(bazel_bin, 'bin', 'bin_java.exe'),
    )
    self.assertEqual('helloworld', ''.join(stdout))

    _, stdout, _ = self.RunProgram(
        ['C:\\Invalid'], executable=os.path.join(bazel_bin, 'bin', 'bin_sh.exe')
    )
    self.assertEqual('helloworld', ''.join(stdout))

    _, stdout, _ = self.RunProgram(['C:\\Invalid'], executable=py_binary)
    self.assertEqual('helloworld', ''.join(stdout))

  # Regression test for https://github.com/bazelbuild/bazel/issues/29819
  def testWindowsNativeLauncherUserAccessControlManifest(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('rules_python')
    self.ScratchFile(
        'BUILD',
        [
            'load("@rules_python//python:py_binary.bzl", "py_binary")',
            'py_binary(',
            '    name = "not_an_installer",',
            '    srcs = ["not_an_installer.py"],',
            ')',
        ],
    )
    self.ScratchFile('not_an_installer.py', ['print("hello")'])

    self.RunBazel(['build', '//:not_an_installer'])
    exe = self.GetTargetExecutable('//:not_an_installer')
    self.assertTrue(os.path.isfile(exe))

    # first, verify the manifest's content
    manifest = xml.etree.ElementTree.fromstring(_get_exe_manifest(exe))
    el = manifest.find(
        './/{urn:schemas-microsoft-com:asm.v3}requestedExecutionLevel'
    )
    self.assertIsNotNone(el, 'no requestedExecutionLevel in manifest')
    self.assertEqual(el.get('level'), 'asInvoker')
    self.assertEqual(el.get('uiAccess'), 'false')

    # then, verify the manifest's effectiveness (would pass as admin even
    # without the fix)
    exit_code, _, stderr = self.RunProgram([exe], allow_failure=True)
    self.AssertExitCode(exit_code, 0, stderr)

  # Regression test for
  # https://github.com/bazelbuild/bazel/pull/24703#issuecomment-2665963637
  def testBuildLaunchersWithClangClOnWindows(self):
    if not self.IsWindows():
      return
    self.AddBazelDep('platforms')
    self.AddBazelDep('rules_cc')
    self.ScratchFile(
        'MODULE.bazel',
        [
            'cc_configure = use_extension(',
            '    "@rules_cc//cc:extensions.bzl", "cc_configure_extension")',
            'use_repo(cc_configure, "local_config_cc")',
            # Register all cc toolchains for Windows
            'register_toolchains("@local_config_cc//:all")',
        ],
        mode='a',
    )
    self.ScratchFile(
        'BUILD',
        [
            'platform(',
            '    name = "x64_windows-clang-cl",',
            '    constraint_values = [',
            '        "@platforms//cpu:x86_64",',
            '        "@platforms//os:windows",',
            '        "@bazel_tools//tools/cpp:clang-cl",',
            '    ],',
            ')',
        ],
    )

    exit_code, _, stderr = self.RunBazel([
        'build',
        '--extra_toolchains=@local_config_cc//:cc-toolchain-x64_windows-clang-cl',
        '--extra_execution_platforms=//:x64_windows-clang-cl',
        '--cxxopt=/std:c++17',
        '--host_cxxopt=/std:c++17',
        '@bazel_tools//src/tools/launcher:launcher',
    ])
    self.AssertExitCode(exit_code, 0, stderr)


if __name__ == '__main__':
  absltest.main()
