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

import hashlib
import json
import os
import re
from absl.testing import absltest
from src.test.py.bazel.bzlmod import remote_repo_contents_cache_test_base


class RemoteRepoContentsCacheRewindingTest(
    remote_repo_contents_cache_test_base.RemoteRepoContentsCacheTestBase
):
  """Tests recovery of repo files lost from the remote cache."""

  def _setupRepoWithSubpackage(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )

    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "filegroup(name=\'root\','
                " srcs=['root.txt'])\")"
            ),
            '  rctx.file("root.txt", "root")',
            (
                '  rctx.file("sub/BUILD", "filegroup(name=\'sub\','
                " srcs=['sub.txt'])\")"
            ),
            '  rctx.file("sub/sub.txt", "sub")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    return self.RepoDir('my_repo')

  def testLostRemoteFile_build(self):
    # Create a repo with two BUILD files (one in a subpackage), build a target
    # from one to cause it to be cached, then build that target again after
    # expunging to verify it is cached.
    # Then, restart the worker and build a target in the other build file.
    repo_dir = self._setupRepoWithSubpackage()

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:root'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'root.txt')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'sub/BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'sub/sub.txt')))

    # After expunging: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:root'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'root.txt')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'sub/BUILD')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'sub/sub.txt')))

    # Lose all remote files.
    self.ClearRemoteCache()

    # Build the other target: fails due to the lost input
    _, _, stderr = self.RunBazel(['build', '@my_repo//sub:sub'])
    # The restart recovers @my_repo. @platforms//host, whose BUILD file is also
    # lost, isn't reloaded since nothing it depends on has changed.
    self.assertEqual(
        1,
        stderr.count(
            'Found transient remote cache error, retrying the build...'
        ),
    )
    canonical_repo_name = repo_dir[repo_dir.rfind('/') + 1 :]
    stderr = '\n'.join(stderr)
    self.assertRegex(
        stderr,
        'external/%s/sub/BUILD with digest .*/.* no longer available in the'
        ' remote cache'
        % re.escape(canonical_repo_name),
    )
    self.assertIn('JUST FETCHED', stderr)
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'root.txt')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'sub/BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'sub/sub.txt')))

    # After expunging again: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//sub:sub'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'root.txt')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'sub/BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'sub/sub.txt')))

  def _loseSubpackage(self):
    """Loses the BUILD file of the subpackage of a cached repo."""
    self.UseUnverifiedRemoteCache()
    self._setupRepoWithSubpackage()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:root'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:root'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.DeleteCasEntry(b"filegroup(name='sub', srcs=['sub.txt'])")

  def testLostRemoteFile_unverifiedCache(self):
    # The cache keeps serving the entry of the repo after losing one of its
    # files. The retry must not use that entry, but fetch the repo.
    self._loseSubpackage()
    _, _, stderr = self.RunBazel(['build', '@my_repo//sub:sub'])
    self.assertEqual(
        1,
        stderr.count(
            'Found transient remote cache error, retrying the build...'
        ),
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # The fetch has uploaded the lost file, so the same server uses the entry
    # again. Changing the repo rule and back makes it look up the entry.
    with open(self.Path('repo.bzl'), 'r') as f:
      repo_bzl = f.read()
    self.ScratchFile('repo.bzl', [repo_bzl, '# changed'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//sub:sub'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(self.Path('repo.bzl'), 'w') as f:
      f.write(repo_bzl)
    _, _, stderr = self.RunBazel(['build', '@my_repo//sub:sub'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # So does a new server.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//sub:sub'])
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertNotIn('retrying the build', stderr)

  def testLostRemoteFile_unverifiedCache_withoutRetriesAndUploads(self):
    # The next build recovers if the failed one isn't retried, even if it can't
    # repair the entry.
    self._loseSubpackage()
    exit_code, _, stderr = self.RunBazel(
        [
            'build',
            '@my_repo//sub:sub',
            '--experimental_remote_cache_eviction_retries=0',
        ],
        allow_failure=True,
    )
    self.AssertExitCode(exit_code, 39, stderr)
    _, _, stderr = self.RunBazel([
        'build',
        '@my_repo//sub:sub',
        '--noremote_upload_local_results',
        '--experimental_remote_cache_eviction_retries=0',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

  def testLostRemoteFile_build_evaluatorReplaced(self):
    # The first command that tracks incremental state after one that doesn't
    # replaces the Skyframe evaluator while it is running. The fetch of a repo
    # with lost files has to be invalidated in the new evaluator for the next
    # command to fetch the repo again. Otherwise, that only happens if the
    # files of external repos are checked for changes.
    self.ScratchFile(
        '.bazelrc',
        ['common --noexperimental_check_external_repository_files'],
        mode='a',
    )
    sub_build = "filegroup(name='sub', visibility=['//visibility:public'])"
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'deleter = use_repo_rule("//:deleter.bzl", "deleter")',
            'deleter(name = "deleter")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'root\')")',
            '  rctx.file("defs.bzl", "MARKER = 1")',
            '  rctx.file("sub/BUILD", "%s")' % sub_build,
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # A repo that is only fetched by the command that replaces the evaluator.
    # Loading the file that defines its repo rule retrieves @my_repo from the
    # cache, fetching it makes the remote cache lose a file of @my_repo that
    # is only read afterwards, when the target it refers to is loaded.
    digest = hashlib.sha256(sub_build.encode()).hexdigest()
    blob_path = os.path.join(self._cas_path, 'cas', digest[:2], digest)
    self.ScratchFile(
        'deleter.bzl',
        [
            'load("@my_repo//:defs.bzl", "MARKER")',
            'def _deleter_impl(rctx):',
            '  if rctx.os.name.startswith("windows"):',
            '    cmd = ["cmd.exe", "/c", "del", %s]'
            % json.dumps(blob_path.replace('/', '\\')),
            '  else:',
            '    cmd = ["rm", %s]' % json.dumps(blob_path),
            '  result = rctx.execute(cmd)',
            '  if result.return_code != 0:',
            '    fail(result.stderr)',
            '  rctx.file(',
            '    "BUILD",',
            (
                "    \"alias(name='sub', actual='%s')\" %"
                ' Label("@my_repo//sub"),'
            ),
            '  )',
            'deleter = repository_rule(_deleter_impl)',
        ],
    )
    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:root'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: cached. This command doesn't track incremental state.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['build', '--notrack_incremental_state', '@my_repo//:root']
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(blob_path))

    # Build the other target: fails due to the lost file
    exit_code, _, stderr = self.RunBazel(
        [
            'build',
            '--experimental_remote_cache_eviction_retries=0',
            '@deleter//:sub',
        ],
        allow_failure=True,
    )
    self.AssertExitCode(exit_code, 39, stderr)
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertIn(
        'sub/BUILD with digest %s/%d is no longer available in the remote cache'
        % (digest, len(sub_build)),
        stderr,
    )

    # The next build fetches the repo again.
    _, _, stderr = self.RunBazel(['build', '@deleter//:sub'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'sub/BUILD')))

  def testLostRemoteFile_bazelignore(self):
    # The .bazelignore file of a repo is only read when one of its packages is
    # first looked up, which can happen long after the repo has been retrieved
    # from the cache. It is prefetched so that its loss can't fail the build.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'root\')")',
            '  rctx.file(".bazelignore", "ignored")',
            '  rctx.file("ignored/BUILD", "fail(\'not ignored\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//...'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: cached. Fetching the repo doesn't look up any of its
    # packages.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['fetch', '--repo=@my_repo'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, '.bazelignore')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Lose the .bazelignore file, which is only read now.
    self.DeleteCasEntry(b'ignored')
    _, _, stderr = self.RunBazel(['build', '@my_repo//...'])
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertNotIn(
        'Found transient remote cache error, retrying the build...', stderr
    )

  def setUpRepoLosingFileBeforePath(self, use_extension):
    # @my_repo is retrieved from the cache to load defs.bzl. The remote cache
    # then loses another file of it, right before ctx.path materializes the
    # entire repo.
    digest = hashlib.sha256(b'lost data').hexdigest()
    blob_path = os.path.join(self._cas_path, 'cas', digest[:2], digest)
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ]
        + (
            [
                'ext = use_extension("//:reader.bzl", "ext")',
                'use_repo(ext, "reader")',
            ]
            if use_extension
            else [
                'reader = use_repo_rule("//:reader.bzl", "reader")',
                'reader(name = "reader")',
            ]
        ),
    )
    self.ScratchFile(
        'BUILD.bazel', ['filegroup(name="uses_reader", srcs=["@reader"])']
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("defs.bzl", "MARKER = 1")',
            '  rctx.file("data.txt", "lost data")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'reader.bzl',
        [
            'load("@my_repo//:defs.bzl", "MARKER")',
            'def _read(ctx):',
            '  if ctx.getenv("LOSE_FILE"):',
            '    if ctx.os.name.startswith("windows"):',
            '      ctx.execute(["cmd.exe", "/c", "del", %s])'
            % json.dumps(blob_path.replace('/', '\\')),
            '    else:',
            '      ctx.execute(["rm", "-f", %s])' % json.dumps(blob_path),
            '  print("READ: " + ctx.read(ctx.path(Label("@my_repo//:data.txt"))))',
            'def _reader_impl(rctx):',
            '  if rctx.attr.read:',
            '    _read(rctx)',
            '  rctx.file("BUILD", "filegroup(name=\'reader\')")',
            'reader = repository_rule(',
            '  _reader_impl,',
            '  attrs = {"read": attr.bool(default = True)},',
            ')',
            'def _ext_impl(mctx):',
            '  _read(mctx)',
            '  reader(name = "reader", read = False)',
            'ext = module_extension(_ext_impl)',
        ],
    )

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@reader'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertIn('READ: lost data', stderr)

    self.RunBazel(['clean', '--expunge'])
    self.assertTrue(os.path.exists(blob_path))

  def doTestLostRemoteFile_retriedByPath(self, use_extension):
    self.setUpRepoLosingFileBeforePath(use_extension)

    _, _, stderr = self.RunBazel(
        ['build', '@reader'], env_add={'LOSE_FILE': '1'}
    )
    stderr = '\n'.join(stderr)
    self.assertIn('is no longer available in the remote cache', stderr)
    self.assertEqual(
        1,
        stderr.count(
            'Found transient remote cache error, retrying the build...'
        ),
    )
    self.assertIn('JUST FETCHED', stderr)
    self.assertIn('READ: lost data', stderr)

  def testLostRemoteFile_moduleExtensionPath(self):
    self.doTestLostRemoteFile_retriedByPath(use_extension=True)

  def testLostRemoteFile_repoRulePath(self):
    self.doTestLostRemoteFile_retriedByPath(use_extension=False)

  def doTestLostRemoteFile_commandWithoutRetries(self, args):
    # Commands without --experimental_remote_cache_eviction_retries report the
    # lost file and leave it to the next command to fetch the repo again.
    self.setUpRepoLosingFileBeforePath(use_extension=True)

    exit_code, _, stderr = self.RunBazel(
        args, env_add={'LOSE_FILE': '1'}, allow_failure=True
    )
    self.AssertExitCode(exit_code, 39, stderr)
    self.assertIn(
        'is no longer available in the remote cache', '\n'.join(stderr)
    )

    _, _, stderr = self.RunBazel(args, env_add={'LOSE_FILE': '1'})
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertIn('READ: lost data', stderr)

  def testLostRemoteFile_moduleExtensionPath_query(self):
    self.doTestLostRemoteFile_commandWithoutRetries(
        ['query', 'deps(//:uses_reader)']
    )

  def testLostRemoteFile_moduleExtensionPath_mod(self):
    self.doTestLostRemoteFile_commandWithoutRetries(
        ['mod', 'show_repo', '@reader']
    )

  def testLostRemoteFile_remoteExecutionUpload(self):
    # Regression test for a crash when a file in a remotely cached repo has
    # been evicted after the analysis phase and this is only noticed while
    # uploading the inputs of a remotely executed action.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "hello")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_data",',
            '  srcs = ["@my_repo//:data.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            ')',
        ],
    )
    repo_dir = self.RepoDir('my_repo')
    args = [
        'build',
        '//main:use_data',
        '--spawn_strategy=remote',
        '--remote_executor=grpc://localhost:' + str(self._worker_port),
        '--rewind_lost_inputs',
        '--experimental_remote_cache_eviction_retries=1',
    ]
    self.RunBazel(args + ['--nobuild'])
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(args + ['--nobuild'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'data.txt')))

    # Analysis is warm, so the eviction is only noticed while uploading the
    # inputs of the action.
    self.DeleteCasEntry(b'hello')
    _, _, stderr = self.RunBazel(args)
    stderr = '\n'.join(stderr)
    self.assertRegex(
        stderr, r'Lost inputs no longer available remotely: data.txt \(.*/5\)'
    )
    # The retried invocation fetches the repo with the lost file again.
    self.assertIn(
        'Found transient remote cache error, retrying the build...', stderr
    )
    self.assertIn('JUST FETCHED', stderr)

  def _setupLostRepoFileActionInput(self, rewind=True):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "hello")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_data",',
            '  srcs = ["@my_repo//:data.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            ')',
        ],
    )
    args = [
        'build',
        '//main:use_data',
        '--rewind_lost_inputs' if rewind else '--norewind_lost_inputs',
    ]
    self.RunBazel(args + ['--nobuild'])
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(args + ['--nobuild'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(
        os.path.exists(os.path.join(self.RepoDir('my_repo'), 'data.txt'))
    )

    # Analysis is warm, so the eviction is only noticed while prefetching the
    # inputs of the action.
    self.DeleteCasEntry(b'hello')
    return args

  def testLostRemoteFile_actionInputWithRewinding(self):
    # Regression test for a crash ("Unexpected source artifact") when action
    # rewinding is asked to recover a lost file of a remotely cached repo.
    args = self._setupLostRepoFileActionInput()
    exit_code, _, stderr = self.RunBazel(
        args + ['--experimental_remote_cache_eviction_retries=0'],
        allow_failure=True,
    )
    self.AssertExitCode(exit_code, 39, stderr)
    self.assertIn(
        "Lost inputs that are source files, which rewinding can't recover:"
        ' data.txt',
        '\n'.join(stderr),
    )

    # The next build fetches the repo again.
    _, _, stderr = self.RunBazel(args)
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

  def testLostRemoteFile_actionInputWithoutRewinding(self):
    # Enabling rewinding wouldn't help, so the error doesn't suggest it.
    args = self._setupLostRepoFileActionInput(rewind=False)
    exit_code, _, stderr = self.RunBazel(
        args + ['--experimental_remote_cache_eviction_retries=0'],
        allow_failure=True,
    )
    self.AssertExitCode(exit_code, 39, stderr)
    stderr = '\n'.join(stderr)
    self.assertIn(
        "Lost inputs that are source files, which rewinding can't recover:"
        ' data.txt',
        stderr,
    )
    self.assertNotIn('pass --rewind_lost_inputs', stderr)

  def testLostRemoteFile_actionInputWithRewinding_retried(self):
    # The retried invocation fetches the repo with the lost file again.
    args = self._setupLostRepoFileActionInput()
    _, _, stderr = self.RunBazel(
        args + ['--experimental_remote_cache_eviction_retries=1']
    )
    stderr = '\n'.join(stderr)
    self.assertIn(
        'Found transient remote cache error, retrying the build...', stderr
    )
    self.assertIn('JUST FETCHED', stderr)

  def testLostRemoteFile_actionInput_unverifiedCache(self):
    # The retried invocation must not retrieve the repo from the entry with the
    # lost file.
    self.UseUnverifiedRemoteCache()
    args = self._setupLostRepoFileActionInput()
    _, _, stderr = self.RunBazel(
        args + ['--experimental_remote_cache_eviction_retries=1']
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

  def testLostRemoteFile_sourceDirectory_retried(self):
    # The files of a source directory aren't inputs of their own, so rewinding
    # doesn't know them. The retried invocation fetches the repo again.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'dir\'])")',
            '  rctx.file("dir/data.txt", "hello")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_dir",',
            '  srcs = ["@my_repo//:dir"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $</data.txt > $@",',
            ')',
        ],
    )
    args = [
        'build',
        '//main:use_dir',
        '--experimental_remote_cache_eviction_retries=1',
    ]
    self.RunBazel(args + ['--nobuild'])
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(args + ['--nobuild'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Analysis is warm, so the eviction is only noticed while preparing the
    # inputs of the action.
    self.DeleteCasEntry(b'hello')
    _, _, stderr = self.RunBazel(args)
    stderr = '\n'.join(stderr)
    self.assertIn(
        'Found transient remote cache error, retrying the build...', stderr
    )
    self.assertIn('JUST FETCHED', stderr)
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')


if __name__ == '__main__':
  absltest.main()
