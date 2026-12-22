# Copyright 2019 The Bazel Authors. All rights reserved.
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

import glob
import os

from absl.testing import absltest
from src.test.py.bazel import test_base


class BazelWindowsSymlinksTest(test_base.TestBase):

  def createProjectFiles(self):
    self.ScratchFile(
        'foo/BUILD',
        [
            'genrule(',
            '    name = "x",',
            '    srcs = ["sample"],',
            '    outs = ["link"],',
            '    tools = ["sym.bat"],',
            '    cmd = "$(location sym.bat) $< $@",',
            ')',
            'genrule(',
            '    name = "y",',
            '    outs = ["dangling-link"],',
            '    tools = ["sym.bat"],',
            '    cmd = "$(location sym.bat) does-not-exist $@",',
            ')',
        ],
    )
    self.ScratchFile(
        'foo/sym.bat', [
            '@set IN=%1',
            '@set OUT=%2',
            r'@mklink %OUT:/=\% %cd%\%IN:/=\%',
        ],
        executable=True)
    self.ScratchFile('foo/sample', [
        'sample',
    ])

  def testWindowsSymlinkedOutput(self):
    self.createProjectFiles()
    self.RunBazel(['build', '//foo:x'])
    exit_code, _, stderr = self.RunBazel(
        ['build', '//foo:y'], allow_failure=True
    )
    self.AssertNotExitCode(exit_code, 0, stderr)

    if not any(['is a dangling symbolic link' in l for l in stderr]):
      self.fail('FAIL:\n | stderr:\n | %s' % '\n | '.join(stderr))

  def testTargetPathToExistingFile(self):
    self.ScratchFile(
        'foo/defs.bzl',
        [
            'def _link_impl(ctx):',
            '    link = ctx.actions.declare_symlink(ctx.label.name)',
            '    ctx.actions.symlink(',
            '        output = link,',
            '        target_path = ctx.attr.target_path,',
            '    )',
            '    return DefaultInfo(files = depset([link]))',
            'link = rule(',
            '    implementation = _link_impl,',
            '    attrs = {"target_path": attr.string()},',
            ')',
        ],
    )
    target = self.ScratchFile('foo/sample', ['sample'])
    self.ScratchFile(
        'foo/BUILD',
        [
            'load(":defs.bzl", "link")',
            'link(',
            '    name = "link",',
            '    target_path = "%s",' % target.replace('\\', '/'),
            ')',
        ],
    )
    # The target isn't an input of the action, so the output must be a link even
    # if the target already exists.
    self.RunBazel(['build', '//foo:link'])
    link = self.Path('bazel-bin/foo/link')
    self.AssertPathIsSymlink(link)
    self.assertTrue(os.readlink(link).endswith('\\foo\\sample'))

  def createJavaProject(self):
    self.ScratchFile('MODULE.bazel')
    self.AddBazelDep('rules_java')
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_library.bzl", "java_library")',
            'java_library(',
            '    name = "a",',
            '    srcs = ["A.java"],',
            ')',
            'java_library(',
            '    name = "b",',
            '    srcs = ["B.java"],',
            '    deps = [":a"],',
            ')',
        ],
    )
    self.ScratchFile('foo/A.java', ['package foo; class A {}'])
    self.ScratchFile('foo/B.java', ['package foo; class B extends A {}'])

  def runBazelWithSymlinks(self, args):
    # A server with other startup options would delete the worker sandboxes.
    return self.RunBazel(['--windows_enable_symlinks'] + args)

  def buildInWorkerSandbox(self, target):
    # Path mapped actions always run in a worker sandbox. With one worker, the
    # second action reuses the sandbox while the JVM has files in it open.
    _, _, stderr = self.runBazelWithSymlinks([
        'build',
        '--experimental_output_paths=strip',
        '--strategy=Javac=worker',
        '--worker_max_instances=Javac=1',
        target,
    ])
    return '\n'.join(stderr)

  def getJdkOfWorker(self):
    """Returns the directory that the only Javac worker's JDK is staged in."""
    _, stdout, _ = self.runBazelWithSymlinks(['info', 'output_base'])
    # Only the JDK that the worker runs from has a java.exe. The sandbox also
    # has the lib/modules of the JDK that Javac compiles against, which is an
    # ordinary input and stays a symlink.
    java_binaries = glob.glob(
        os.path.join(
            stdout[0], 'bazel-workers/*Javac*/_main/external/*/bin/java.exe'
        )
    )
    self.assertLen(java_binaries, 1)
    return os.path.dirname(os.path.dirname(java_binaries[0]))

  def testJavacWorkerStartsInWorkerSandbox(self):
    self.createJavaProject()

    self.assertIn('2 worker', self.buildInWorkerSandbox('//foo:b'))

    # On Windows Server 2022 the JVM also starts if lib/modules is a symlink, so
    # check how it was staged.
    jdk = self.getJdkOfWorker()
    modules = os.path.join(jdk, 'lib', 'modules')
    self.assertTrue(os.path.isfile(modules), modules)
    self.assertFalse(self.IsReparsePoint(modules), modules)
    # A hard link changes the change time of the source file, so other files
    # stay symlinks.
    self.AssertPathIsSymlink(os.path.join(jdk, 'bin', 'java.exe'))

  def testWorkerStartsIfSandboxOfEarlierServerCannotBeDeleted(self):
    self.createJavaProject()
    self.assertIn('1 worker', self.buildInWorkerSandbox('//foo:a'))
    modules = os.path.join(self.getJdkOfWorker(), 'lib', 'modules')
    # Python's open() doesn't let others delete the file, like a virus scanner
    # or a process that outlived the server.
    with open(modules, 'rb'):
      self.runBazelWithSymlinks(['shutdown'])
      self.assertTrue(os.path.exists(modules), modules)

      # The first worker of the next server would have the same ID.
      self.ScratchFile('foo/A.java', ['package foo; class A { int i; }'])
      stderr = self.buildInWorkerSandbox('//foo:a')
      self.assertIn('Could not delete old worker directories (1)', stderr)
      self.assertIn('1 worker', stderr)
      self.assertTrue(os.path.exists(modules), modules)

  def createProjectWithRunfiles(self):
    self.ScratchFile(
        'foo/defs.bzl',
        [
            'def _tool_impl(ctx):',
            '    tool = ctx.actions.declare_file(ctx.label.name + ".bat")',
            '    ctx.actions.write(',
            '        output = tool,',
            r'        content = "@type \"%~f0.runfiles\\_main\\foo\\data\"",',
            '        is_executable = True,',
            '    )',
            '    return DefaultInfo(',
            '        executable = tool,',
            '        runfiles = ctx.runfiles(files = [ctx.file.data]),',
            '    )',
            'tool = rule(',
            '    implementation = _tool_impl,',
            '    attrs = {"data": attr.label(allow_single_file = True)},',
            '    executable = True,',
            ')',
        ],
    )
    self.ScratchFile(
        'foo/BUILD',
        [
            'load(":defs.bzl", "tool")',
            'tool(',
            '    name = "tool",',
            '    data = "data",',
            ')',
            'genrule(',
            '    name = "gen",',
            '    outs = ["out.txt"],',
            '    cmd_bat = "call $(location :tool) > $@",',
            '    tools = [":tool"],',
            ')',
        ],
    )

  def assertRunfileContents(self, contents, *, enable_symlinks, links_flag):
    self.ScratchFile('foo/data', [contents])
    self.ScratchFile(
        '.bazelrc',
        [
            'startup --%swindows_enable_symlinks'
            % ('' if enable_symlinks else 'no'),
            'common --spawn_strategy=local',
            'common --enable_runfiles',
            'common ' + links_flag,
        ],
    )
    self.RunBazel(['build', '//foo:gen'])
    self.AssertFileContentContains(self.Path('bazel-bin/foo/out.txt'), contents)

  def testEditOfCopiedRunfile(self):
    for links_flag in ['--build_runfile_links', '--nobuild_runfile_links']:
      with self.subTest(links_flag):
        self.createProjectWithRunfiles()
        # The edits don't change the size of the file.
        for contents in ['one', 'two', 'six']:
          self.assertRunfileContents(
              contents, enable_symlinks=False, links_flag=links_flag
          )

  def testCopiedRunfileAfterChangeOfBuildRunfileLinks(self):
    self.createProjectWithRunfiles()
    # With --nobuild_runfile_links, the tree is updated outside of the action
    # that creates it with --build_runfile_links. The latter must not be an
    # action cache hit after that, even though its inputs are the same as when
    # it last ran.
    for contents, enable_symlinks, links_flag in [
        ('one', False, '--build_runfile_links'),
        ('two', False, '--nobuild_runfile_links'),
        ('one', False, '--build_runfile_links'),
        ('two', False, '--nobuild_runfile_links'),
        ('one', True, '--build_runfile_links'),
    ]:
      self.assertRunfileContents(
          contents, enable_symlinks=enable_symlinks, links_flag=links_flag
      )

  def testRunfilesAfterChangeOfWindowsEnableSymlinks(self):
    for links_flag in ['--build_runfile_links', '--nobuild_runfile_links']:
      with self.subTest(links_flag):
        self.createProjectWithRunfiles()
        for contents, enable_symlinks in [
            ('one', False),
            ('two', True),
            ('six', True),
            ('ten', False),
            ('one', False),
        ]:
          self.assertRunfileContents(
              contents,
              enable_symlinks=enable_symlinks,
              links_flag=links_flag,
          )

  def createProjectWithWorker(self):
    self.AddBazelDep('rules_java')
    # A backslash is an escape character in .bazelrc.
    disk_cache = self.ScratchDir('disk_cache').replace('\\', '/')
    self.ScratchFile(
        '.bazelrc',
        [
            'startup --nowindows_enable_symlinks',
            'common --enable_runfiles',
            'common --nobuild_runfile_links',
            'common --strategy=ReadRunfile=worker',
            'common --disk_cache=' + disk_cache,
        ],
    )
    self.ScratchFile(
        'foo/defs.bzl',
        [
            'def _read_runfile_impl(ctx):',
            '    out = ctx.actions.declare_file(ctx.label.name + ".txt")',
            '    flags = ctx.actions.declare_file(ctx.label.name + ".flags")',
            '    ctx.actions.write(flags, "")',
            '    worker = ctx.executable._worker',
            '    ctx.actions.run(',
            '        executable = worker,',
            '        arguments = [',
            '            worker.path + ".runfiles/_main/foo/data.txt",',
            '            out.path,',
            '            "@" + flags.path,',
            '        ],',
            '        inputs = [flags],',
            '        outputs = [out],',
            '        mnemonic = "ReadRunfile",',
            '        execution_requirements = {',
            # Only the runfile should come from the disk cache.
            '            "no-cache": "1",',
            '            "requires-worker-protocol": "json",',
            '            "supports-workers": "1",',
            '        },',
            '    )',
            '    return DefaultInfo(files = depset([out]))',
            'read_runfile = rule(',
            '    implementation = _read_runfile_impl,',
            '    attrs = {',
            '        "_worker": attr.label(',
            '            default = "//foo:worker",',
            '            cfg = "exec",',
            '            executable = True,',
            '        ),',
            '    },',
            ')',
        ],
    )
    self.ScratchFile(
        'foo/BUILD',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'load(":defs.bzl", "read_runfile")',
            'genrule(',
            '    name = "data",',
            '    srcs = ["data.in"],',
            '    outs = ["data.txt"],',
            '    cmd_bat = "type $< > $@",',
            ')',
            'java_binary(',
            '    name = "worker",',
            '    srcs = ["Worker.java"],',
            '    data = ["data.txt"],',
            '    main_class = "foo.Worker",',
            ')',
            'read_runfile(name = "out")',
        ],
    )
    self.ScratchFile(
        'foo/Worker.java',
        [
            'package foo;',
            'import java.io.FileInputStream;',
            'import java.nio.file.Files;',
            'import java.nio.file.Path;',
            'import java.util.Scanner;',
            'public class Worker {',
            # Windows can't delete the file while this stream is open. That
            # isn't the case for a stream from Files.newInputStream.
            '  private static FileInputStream runfile;',
            '  public static void main(String[] args) throws Exception {',
            '    Scanner requests = new Scanner(System.in);',
            '    while (requests.hasNextLine()) {',
            '      requests.nextLine();',
            '      runfile = new FileInputStream(args[0]);',
            '      Files.write(Path.of(args[1]), runfile.readAllBytes());',
            r'      System.out.println("{\"exitCode\": 0}");',
            '    }',
            '  }',
            '}',
        ],
    )

  def assertWorkerReadsRunfile(self, contents, flags=()):
    self.ScratchFile('foo/data.in', [contents])
    _, _, stderr = self.RunBazel(['build', '//foo:out', *flags])
    self.assertRegex('\n'.join(stderr), r'processes: .*\bworker\b')
    self.AssertFileContentContains(self.Path('bazel-bin/foo/out.txt'), contents)

  def testEditOfCopiedRunfileInUseByIdleWorker(self):
    self.createProjectWithWorker()
    self.assertWorkerReadsRunfile('one')
    # The worker of the previous build still has the copy open.
    self.assertWorkerReadsRunfile('two')

  def testChangedRunfileOfWorkerIsOnlyInCache(self):
    self.createProjectWithWorker()
    self.assertWorkerReadsRunfile('one')
    self.assertWorkerReadsRunfile('two')
    # The tree has a copy of the previous version, and the current one is only
    # downloaded for the worker.
    self.assertWorkerReadsRunfile('one', ['--remote_download_outputs=minimal'])


if __name__ == '__main__':
  absltest.main()
