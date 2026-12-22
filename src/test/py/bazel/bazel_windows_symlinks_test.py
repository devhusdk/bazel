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


if __name__ == '__main__':
  absltest.main()
