# pylint: disable=g-backslash-continuation
# Copyright 2025 The Bazel Authors. All rights reserved.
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
# pylint: disable=g-bad-todo
# pylint: disable=g-long-ternary

import hashlib
import json
import os
import pathlib
import shutil
import tempfile
import time

from absl.testing import absltest
from src.test.py.bazel import test_base


class RepoContentsCacheTest(test_base.TestBase):

  def setUp(self):
    test_base.TestBase.setUp(self)
    self.repo_contents_cache = tempfile.mkdtemp(dir=self._tests_root).replace(
        '\\', '/'
    )
    self.ScratchFile(
        '.bazelrc',
        [
            'build --verbose_failures',
            'common --repo_contents_cache=%s' % self.repo_contents_cache,
        ],
    )

  def cacheEntries(self):
    """The recorded inputs files of the entries in the repo contents cache."""
    # Entries live in the layout directory; the old layout directly in the
    # cache directory is garbage collected as well, but never written.
    layout = os.path.join(self.repo_contents_cache, 'v2')
    entries = set()
    if not os.path.isdir(layout):
      return entries
    for l1 in os.listdir(layout):
      l1_path = os.path.join(layout, l1)
      if l1 == '_trash' or not os.path.isdir(l1_path):
        continue
      try:
        l2s = os.listdir(l1_path)
      except FileNotFoundError:
        # A GC of a server that is still running removed the directory of the
        # predeclared inputs hash after deleting its last entry.
        continue
      for l2 in l2s:
        if l2.endswith('.recorded_inputs'):
          entries.add(os.path.join(l1_path, l2))
    return entries

  def hasCacheEntry(self):
    return bool(self.cacheEntries())

  def myRepoEntries(self):
    """The cache entries of the `my_repo` of the GC tests."""
    entries = set()
    for recorded_inputs in self.cacheEntries():
      build_file = os.path.join(
          recorded_inputs[: -len('.recorded_inputs')], 'BUILD'
      )
      if 'haha' in self.readEntryFile(build_file):
        entries.add(recorded_inputs)
    return entries

  def readEntryFile(self, path):
    """The content of a file of a cache entry, or '' if GC deleted it."""
    try:
      with open(path) as f:
        return f.read()
    except FileNotFoundError:
      return ''

  def sleepUntilMyRepoCollected(self):
    """Waits for the GC to delete the entries that servers released."""
    for _ in range(10):
      if not self.myRepoEntries():
        return
      time.sleep(0.5)
    self.fail('entries of my_repo still in the cache after 5 seconds')

  def collectWithAnotherServer(self):
    """Collects the entries of servers that are gone, with another server.

    The other server may use entries that are the same, which stay.
    """
    self.assertNotEmpty(self.myRepoEntries())
    self.ScratchFile('gc/MODULE.bazel')
    self.ScratchFile('gc/BUILD.bazel')
    self.CopyFile(self.Path('.bazelrc'), 'gc/.bazelrc')
    self.RunBazel(
        [
            'build',
            '--repo_contents_cache_gc_max_age=1ms',
            '--repo_contents_cache_gc_idle_delay=1ms',
            '//:all',
        ],
        cwd=self.Path('gc'),
    )
    for _ in range(10):
      if not self.myRepoEntries():
        return
      time.sleep(0.5)
    self.fail('entries of exited servers still in the cache after 5 seconds')

  def sleepUntilCacheEmpty(self):
    for _ in range(10):
      if not self.hasCacheEntry():
        return
      time.sleep(0.5)
    self.fail('repo contents cache still not empty after 5 seconds')

  def repoDir(self, repo_name, cwd=None):
    _, stdout, _ = self.RunBazel(['info', 'output_base'], cwd=cwd)
    self.assertLen(stdout, 1)
    output_base = stdout[0].strip()

    _, stdout, _ = self.RunBazel(['mod', 'dump_repo_mapping', ''], cwd=cwd)
    self.assertLen(stdout, 1)
    mapping = json.loads(stdout[0])
    canonical_repo_name = mapping[repo_name]

    return output_base + '/external/' + canonical_repo_name

  def assertRepoCached(self, repo_dir):
    """Assert that a repo dir is a symlink into the repo contents cache."""
    try:
      target_path = os.readlink(repo_dir)
      real_target_path = os.path.realpath(target_path)
      real_repo_contents_cache = os.path.realpath(self.repo_contents_cache)
      for parent in pathlib.Path(real_target_path).parents:
        if parent.samefile(real_repo_contents_cache):
          return
      self.fail(
          'repo target dir %s is not in the repo contents cache %s'
          % (real_target_path, real_repo_contents_cache)
      )
    except OSError:
      self.fail('repo_dir %s is not a symlink or junction' % repo_dir)

  def assertRepoNotCached(self, repo_dir):
    """Assert that a repo dir is NOT a symlink into the repo contents cache."""
    try:
      target_path = os.readlink(repo_dir)
      real_target_path = os.path.realpath(target_path)
      real_repo_contents_cache = os.path.realpath(self.repo_contents_cache)
      for parent in pathlib.Path(real_target_path).parents:
        if parent.samefile(real_repo_contents_cache):
          self.fail(
              'repo with cross-repo symlinks should not be cached, but %s'
              ' points into %s' % (real_target_path, real_repo_contents_cache)
          )
    except OSError:
      pass  # Not a symlink means not cached, which is expected

  def testOutputBaseInsideRepoContentsCache_rejected(self):
    _, stdout, _ = self.RunBazel(['info', 'output_base'])
    output_base = stdout[0].strip()

    # The command fails with an error rather than a crash, and the server stays
    # usable.
    exit_code, _, stderr = self.RunBazel(
        ['info', '--repo_contents_cache=' + output_base], allow_failure=True
    )
    self.assertNotEqual(exit_code, 0)
    self.assertNotEqual(exit_code, 37)
    self.assertIn('is inside the repo contents cache', '\n'.join(stderr))
    self.RunBazel(['info'])

  def testLockNotAcquirable_degradesToNoCache(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # A directory in place of the lock file makes acquiring the lock fail.
    layout = os.path.join(self.repo_contents_cache, 'v2')
    os.mkdir(layout)
    lock_path = os.path.join(layout, 'gc_lock')
    os.mkdir(lock_path)

    # The command runs without the repo contents cache instead of failing.
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('Disabling the repo contents cache for this command', stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertRepoNotCached(self.repoDir('my_repo'))

    # Once the lock can be acquired again, the next command uses the cache.
    os.rmdir(lock_path)
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertRepoCached(self.repoDir('my_repo'))

  def testCachedAfterCleanExpunge(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    # Verify that the repo directory under the output base is a symlink or
    # junction into the repo contents cache.
    repo_dir = self.repoDir('my_repo')
    try:
      target_path = os.readlink(repo_dir)
      real_target_path = os.path.realpath(target_path)
      real_repo_contents_cache = os.path.realpath(self.repo_contents_cache)
      for parent in pathlib.Path(real_target_path).parents:
        if parent.samefile(real_repo_contents_cache):
          break
      else:
        self.fail(
            'repo target dir %s is not in the repo contents cache %s'
            % (real_target_path, real_repo_contents_cache)
        )
    except OSError:
      self.fail('repo_dir %s is not a symlink or junction' % repo_dir)

    # After expunging: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging, without using repo contents cache: not cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['build', '--repo_contents_cache=', '@my_repo//:haha']
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

  def testNotCachedWhenPredeclaredInputsChange(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo", data = 1)',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl, attrs={"data":attr.int()})',
        ],
    )

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Change predeclared inputs: not cached
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo", data = 2)',
        ],
    )
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Change back to previous predeclared inputs: cached (even after expunging)
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo", data = 1)',
        ],
    )
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testNotCachedWhenRecordedInputsChange(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.watch(Label("@//:data.txt"))',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    # First fetch: not cached
    self.ScratchFile('data.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Change recorded inputs: not cached
    self.ScratchFile('data.txt', ['two'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Change back to previous recorded inputs: cached (even after expunging)
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('data.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testNotCachedWhenRecordedInputsChange_envVar(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.getenv("LOLOL")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    # First fetch: not cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], env_add={'LOLOL': 'lol'}
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Change recorded inputs: not cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], env_add={'LOLOL': 'kek'}
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Change back to previous recorded inputs: cached (even after expunging)
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], env_add={'LOLOL': 'lol'}
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testNoThrashingBetweenWorkspaces(self):
    module_bazel_lines = [
        'repo = use_repo_rule("//:repo.bzl", "repo")',
        'repo(name = "my_repo")',
    ]
    repo_bzl_lines = [
        'def _repo_impl(rctx):',
        '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
        '  rctx.watch(Label("@//:data.txt"))',
        '  print("JUST FETCHED")',
        '  return rctx.repo_metadata(reproducible=True)',
        'repo = repository_rule(_repo_impl)',
    ]
    # Set up two workspaces with exactly the same repo definition (same
    # predeclared inputs)
    dir_a = self.ScratchDir('a')
    dir_b = self.ScratchDir('b')
    self.ScratchFile('a/MODULE.bazel', module_bazel_lines)
    self.ScratchFile('b/MODULE.bazel', module_bazel_lines)
    self.ScratchFile('a/BUILD.bazel')
    self.ScratchFile('b/BUILD.bazel')
    self.ScratchFile('a/repo.bzl', repo_bzl_lines)
    self.ScratchFile('b/repo.bzl', repo_bzl_lines)
    self.CopyFile(self.Path('.bazelrc'), 'a/.bazelrc')
    self.CopyFile(self.Path('.bazelrc'), 'b/.bazelrc')

    # First fetch in A: not cached
    self.ScratchFile('a/data.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_a)
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Fetch in B (with same 'data.txt'): cached
    self.ScratchFile('b/data.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_b)
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Change 'b/data.txt': not cached
    self.ScratchFile('b/data.txt', ['two'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_b)
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Building A again even after expunging: cached
    self.RunBazel(['clean', '--expunge'], cwd=dir_a)
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_a)
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testGc_singleServer_gcAfterCacheHit(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging, but with a very quick GC delay & max age: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel([
        'build',
        '--repo_contents_cache_gc_max_age=1ms',
        '--repo_contents_cache_gc_idle_delay=1ms',
        '@my_repo//:haha',
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Released at the end of the command, so the GC of the same server
    # collects it, and the next command fetches it again
    self.sleepUntilMyRepoCollected()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)

    # Collected once the server is gone
    self.RunBazel(['shutdown'])
    self.collectWithAnotherServer()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)

  def testGc_singleServer_gcAfterCacheMiss(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # First fetch: not cached
    _, _, stderr = self.RunBazel([
        'build',
        '--repo_contents_cache_gc_max_age=1ms',
        '--repo_contents_cache_gc_idle_delay=1ms',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Released at the end of the command, so the GC of the same server
    # collects it, and the next command fetches it again
    self.sleepUntilMyRepoCollected()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)

    # Collected once the server is gone
    self.RunBazel(['shutdown'])
    self.collectWithAnotherServer()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)

  def testGc_multipleServers(self):
    module_bazel_lines = [
        'repo = use_repo_rule("//:repo.bzl", "repo")',
        'repo(name = "my_repo")',
    ]
    repo_bzl_lines = [
        'def _repo_impl(rctx):',
        '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
        '  print("JUST FETCHED")',
        '  return rctx.repo_metadata(reproducible=True)',
        'repo = repository_rule(_repo_impl)',
    ]
    # Set up two workspaces with exactly the same repo definition (same
    # predeclared inputs)
    dir_a = self.ScratchDir('a')
    dir_b = self.ScratchDir('b')
    self.ScratchFile('a/MODULE.bazel', module_bazel_lines)
    self.ScratchFile('b/MODULE.bazel', module_bazel_lines)
    self.ScratchFile('a/BUILD.bazel')
    self.ScratchFile('b/BUILD.bazel')
    self.ScratchFile('a/repo.bzl', repo_bzl_lines)
    self.ScratchFile('b/repo.bzl', repo_bzl_lines)
    self.CopyFile(self.Path('.bazelrc'), 'a/.bazelrc')
    self.CopyFile(self.Path('.bazelrc'), 'b/.bazelrc')

    # First fetch in A: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_a)
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Fetch in B with subsequent GC run: cached
    _, _, stderr = self.RunBazel(
        [
            'build',
            '--repo_contents_cache_gc_max_age=1ms',
            '--repo_contents_cache_gc_idle_delay=1ms',
            '@my_repo//:haha',
        ],
        cwd=dir_b,
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Neither server holds the entry between commands, so the GC of B collects
    # it. The next command of B fetches it again, and A gets that from the cache.
    self.sleepUntilMyRepoCollected()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_b)
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_a)
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)

    # Collected once no server uses it, and A fetches again.
    self.RunBazel(['shutdown'], cwd=dir_a)
    self.RunBazel(['shutdown'], cwd=dir_b)
    self.collectWithAnotherServer()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_a)
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)

  def testDisableDownloadCacheHits(self):
    archive = self.ScratchFile('archive/data.txt', ['data'])
    with open(archive, 'rb') as f:
      sha256 = hashlib.sha256(f.read()).hexdigest()
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(',
            '    name = "my_repo",',
            '    sha256 = "%s",' % sha256,
            '    url = "%s",' % pathlib.Path(archive).as_uri(),
            ')',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.download(rctx.attr.url, "data.txt", rctx.attr.sha256)',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(',
            '    _repo_impl,',
            '    attrs = {"sha256": attr.string(), "url": attr.string()},',
            ')',
        ],
    )
    repository_cache = tempfile.mkdtemp(dir=self._tests_root).replace(
        '\\', '/'
    )
    query = ['query', '--repository_cache=' + repository_cache, '@my_repo//:haha']
    disabled = query + ['--repository_disable_download']
    strict = disabled + ['--experimental_repository_disable_download_cache_hits']

    def discard_fetched():
      self.RunBazel(['clean', '--expunge'])
      for entry in self.myRepoEntries():
        os.remove(entry)

    self.RunBazel(query)
    discard_fetched()

    # The archive is in the download cache, but must not be extracted.
    exit_code, _, stderr = self.RunBazel(strict, allow_failure=True)
    self.AssertNotExitCode(exit_code, 0, stderr)
    self.assertIn('download is disabled', '\n'.join(stderr))
    self.assertEmpty(self.myRepoEntries())

    # The failure isn't remembered by the server.
    _, stdout, _ = self.RunBazel(disabled)
    self.assertIn('@my_repo//:haha', stdout)
    self.assertLen(self.myRepoEntries(), 1)

    # A repo in the repo contents cache is used.
    self.RunBazel(['clean', '--expunge'])
    _, stdout, _ = self.RunBazel(strict)
    self.assertIn('@my_repo//:haha', stdout)

  def testDisableDownloadCacheHits_refusedDownloadIgnoresAllowFail(self):
    archive = self.ScratchFile('archive/data.txt', ['data'])
    with open(archive, 'rb') as f:
      sha256 = hashlib.sha256(f.read()).hexdigest()
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
        ]
        + [
            line
            for name, sha, how in (
                ('my_repo', sha256, 'blocking'),
                ('async', sha256, 'async'),
                ('unpinned', '', 'blocking'),
                ('extract', sha256, 'extract'),
            )
            for line in (
                'repo(',
                '    name = "%s",' % name,
                '    how = "%s",' % how,
                '    sha256 = "%s",' % sha,
                '    url = "%s",' % pathlib.Path(archive).as_uri(),
                ')',
            )
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  args = {',
            '    "url": rctx.attr.url,',
            '    "sha256": rctx.attr.sha256,',
            '    "allow_fail": True,',
            '  }',
            '  if rctx.attr.how == "extract":',
            '    result = rctx.download_and_extract(type = "zip", **args)',
            '  else:',
            '    result = rctx.download(',
            '        output = "data.txt",',
            '        block = rctx.attr.how == "blocking",',
            '        **args',
            '    )',
            '    if rctx.attr.how == "async":',
            '      result = result.wait()',
            '  name = "found" if result.success else "fallback"',
            '  rctx.file("BUILD", "filegroup(name=\'%s\')" % name)',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(',
            '    _repo_impl,',
            '    attrs = {',
            '        "how": attr.string(),',
            '        "sha256": attr.string(),',
            '        "url": attr.string(),',
            '    },',
            ')',
        ],
    )
    disabled = ['query', '--repository_disable_download']
    strict = disabled + ['--experimental_repository_disable_download_cache_hits']

    for repo in ('my_repo', 'async', 'unpinned', 'extract'):
      exit_code, _, stderr = self.RunBazel(
          strict + ['@%s//:all' % repo], allow_failure=True
      )
      self.AssertNotExitCode(exit_code, 0, stderr)
      self.assertIn('download is disabled', '\n'.join(stderr))

    # No fallback is left for a command that allows downloads.
    for repo in ('my_repo', 'async', 'unpinned'):
      _, stdout, _ = self.RunBazel(['query', '@%s//:all' % repo])
      self.assertEqual(['@%s//:found' % repo], stdout)

  def testReverseDependencyDirection(self):
    # Set up two repos that retain their predeclared input hashes across two
    #  builds but still reverse their dependency direction. Depending on how
    # repo cache candidates are checked, this could lead to a Skyframe cycle.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(',
            '  name = "foo",',
            '  deps_file = "//:foo_deps.txt",',
            ')',
            'repo(',
            '  name = "bar",',
            '  deps_file = "//:bar_deps.txt",',
            ')',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  deps = rctx.read(rctx.attr.deps_file).splitlines()',
            '  output = ""',
            '  for dep in deps:',
            '    if dep:',
            '      output += "{}: {}\\n".format(dep, rctx.read(Label(dep)))',
            '  rctx.file("output.txt", output)',
            '  rctx.file("BUILD", "exports_files([\'output.txt\'])")',
            '  print("JUST FETCHED: %s" % rctx.original_name)',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(',
            '  implementation = _repo_impl,',
            '  attrs = {',
            '    "deps_file": attr.label(),  }',
            ')',
        ],
    )

    self.ScratchFile('foo_deps.txt', ['@bar//:output.txt'])
    self.ScratchFile('bar_deps.txt', [''])

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@foo//:output.txt'])
    self.assertIn('JUST FETCHED: bar', '\n'.join(stderr))
    self.assertIn('JUST FETCHED: foo', '\n'.join(stderr))

    # After expunging and reversing the dependency direction: not cached
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('foo_deps.txt', [''])
    self.ScratchFile('bar_deps.txt', ['@foo//:output.txt'])
    self.RunBazel(['build', '@foo//:output.txt'])

  def doTestRepoContentsCacheDeleted(self, check_external_repository_files):
    repo_contents_cache = self.ScratchDir('repo_contents_cache')
    workspace = self.ScratchDir('workspace')
    extra_args = [
        '--experimental_check_external_repository_files=%s'
        % str(check_external_repository_files).lower(),
        '--repo_contents_cache=%s' % repo_contents_cache,
    ]

    self.ScratchFile(
        'workspace/MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'workspace/BUILD.bazel',
        [
            'genrule(',
            '  name = "gen",',
            '  srcs = ["@my_repo//:haha", "in.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $(SRCS) > $(OUTS)",',
            ')',
        ],
    )
    self.ScratchFile(
        'workspace/repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "filegroup(name=\'haha\','
                " srcs=['a.txt'], visibility=['//visibility:public'])\")"
            ),
            '  rctx.file("a.txt", "hello world")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # First fetch: not cached
    self.ScratchFile('workspace/in.txt', ['1'])
    _, _, stderr = self.RunBazel(
        [
            'build',
            '//:gen',
        ]
        + extra_args,
        cwd=workspace,
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world1\n')

    # Second fetch: cached
    self.ScratchFile('workspace/in.txt', ['2'])
    _, _, stderr = self.RunBazel(
        [
            'build',
            '//:gen',
        ]
        + extra_args,
        cwd=workspace,
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world2\n')

    # Delete the entire repo contents cache and fetch again: not cached
    # Avoid access denied on Windows due to files being read-only by moving to
    # a different location instead.
    os.rename(repo_contents_cache, repo_contents_cache + '_deleted')
    self.ScratchFile('workspace/in.txt', ['3'])
    _, _, stderr = self.RunBazel(
        ['build', '//:gen'] + extra_args,
        cwd=workspace,
    )
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world3\n')

    # Second fetch after deletion: cached
    self.ScratchFile('workspace/in.txt', ['4'])
    _, _, stderr = self.RunBazel(
        ['build', '//:gen'] + extra_args,
        cwd=workspace,
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertNotIn('WARNING', '\n'.join(stderr))
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world4\n')

    # Delete the entire repo contents cache and fetch again with a different
    # path: not cached
    # Avoid access denied on Windows due to files being read-only by moving to
    # a different location instead.
    os.rename(repo_contents_cache, repo_contents_cache + '_deleted_again')
    self.ScratchFile('workspace/in.txt', ['5'])
    _, _, stderr = self.RunBazel(
        ['build', '//:gen']
        + extra_args
        + [
            '--repo_contents_cache=%s' % repo_contents_cache + '2',
        ],
        cwd=workspace,
    )
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNotIn('WARNING', stderr)
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world5\n')

  def enableReadOnly(self):
    with open(self.Path('.bazelrc'), 'at') as f:
      f.write('common --experimental_repo_contents_cache_read_only\n')

  def testCachedRepoIsReadOnly(self):
    if self.IsWindows():
      self.skipTest('the flag has no effect on Windows')
    if os.geteuid() == 0:
      self.skipTest('root can write to read-only files')
    self.enableReadOnly()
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.file("sub/data", "data")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.RunBazel(['build', '@my_repo//:haha'])
    repo_dir = self.repoDir('my_repo')
    self.assertRepoCached(repo_dir)
    contents_dir = os.path.realpath(repo_dir)

    # Writes through the symlink into the cache fail instead of changing the
    # repo for every workspace that uses the cache.
    with self.assertRaises(PermissionError):
      open(os.path.join(repo_dir, 'BUILD'), 'a').close()
    with self.assertRaises(PermissionError):
      open(os.path.join(repo_dir, 'sub/data'), 'w').close()
    with self.assertRaises(PermissionError):
      open(os.path.join(repo_dir, 'sub/new_file'), 'w').close()

    # GC deletes the read-only entry once the server that uses it is gone.
    self.RunBazel(['shutdown'])
    self.collectWithAnotherServer()
    trash_dir = os.path.join(self.repo_contents_cache, 'v2', '_trash')
    for _ in range(10):
      if not os.path.exists(contents_dir) and not os.listdir(trash_dir):
        return
      time.sleep(0.5)
    self.fail('read-only cache entry %s not deleted' % contents_dir)

  def testReposWithIdenticalContentsShareThem(self):
    if self.IsWindows():
      self.skipTest('the flag has no effect on Windows')
    self.enableReadOnly()
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    repo_bzl = [
        'def _repo_impl(rctx):',
        '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
        '  rctx.file("sub/data", "data")',
        '  return rctx.repo_metadata(reproducible=True)',
        'repo = repository_rule(_repo_impl)',
    ]
    self.ScratchFile('repo.bzl', repo_bzl)
    self.RunBazel(['build', '@my_repo//:haha'])

    # An edit to the .bzl file that doesn't change what the repo contains
    # fetches it again into a new entry, which the idle collection makes
    # share the contents.
    self.ScratchFile('repo.bzl', repo_bzl + ['# edited'])
    self.RunBazel(
        ['build', '--repo_contents_cache_gc_idle_delay=1ms', '@my_repo//:haha']
    )

    shared_dir = os.path.realpath(
        os.path.join(self.repo_contents_cache, '_shared')
    )
    for _ in range(10):
      entries = self.myRepoEntries()
      contents = {
          os.path.realpath(e[: -len('.recorded_inputs')]) for e in entries
      }
      if len(contents) == 1 and os.path.dirname(contents.pop()) == shared_dir:
        self.assertLen(entries, 2)
        with open(os.path.join(self.repoDir('my_repo'), 'sub/data')) as f:
          self.assertEqual(f.read(), 'data')
        return
      time.sleep(0.5)
    self.fail('entries of my_repo %s do not share their contents' % entries)

  def testVendorCachedRepo_readOnly(self):
    self.enableReadOnly()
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.file("sub/data", "data")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.RunBazel(['build', '@my_repo//:haha'])
    self.assertRepoCached(self.repoDir('my_repo'))

    self.RunBazel(['vendor', '--vendor_dir=vendor', '--repo=@my_repo'])

    # Vendored repos are meant to be edited, even if they were copied from a
    # read-only cache entry.
    vendor_dir = os.path.join(self._test_cwd, 'vendor')
    (vendored_repo,) = [
        d for d in os.listdir(vendor_dir) if d.endswith('my_repo')
    ]
    vendored_repo = os.path.join(vendor_dir, vendored_repo)
    with open(os.path.join(vendored_repo, 'BUILD'), 'a') as f:
      f.write('# edited\n')
    with open(os.path.join(vendored_repo, 'sub/data'), 'w') as f:
      f.write('edited')
    with open(os.path.join(vendored_repo, 'sub/new_file'), 'w') as f:
      f.write('new')
    os.rename(
        os.path.join(vendored_repo, 'sub'),
        os.path.join(vendored_repo, 'renamed'),
    )

  def testCacheEntryContentsDeleted(self):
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
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    repo_dir = self.repoDir('my_repo')
    self.assertRepoCached(repo_dir)

    # Delete the contents of the cache entry, but keep its recorded inputs
    # file, as if another process removed the directory between two commands.
    contents_dir = os.path.realpath(repo_dir)
    self.assertTrue(os.path.exists(contents_dir + '.recorded_inputs'))
    # Avoid access denied on Windows due to files being read-only by moving to
    # a different location instead.
    os.rename(contents_dir, self.ScratchDir('deleted_entry') + '/contents')

    # The missing entry is a cache miss in the running server.
    _, _, stderr = self.RunBazel(['query', '@my_repo//...'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertRepoCached(repo_dir)
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # And in a fresh server.
    contents_dir = os.path.realpath(repo_dir)
    self.RunBazel(['shutdown'])
    os.rename(contents_dir, self.ScratchDir('deleted_entry_again') + '/contents')
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertRepoCached(repo_dir)

  def testRepoContentsCacheDeleted_withCheckExternalRepositoryFiles(self):
    self.doTestRepoContentsCacheDeleted(check_external_repository_files=True)

  def testRepoContentsCacheDeleted_withoutCheckExternalRepositoryFiles(self):
    self.doTestRepoContentsCacheDeleted(check_external_repository_files=False)

  def doTestCachedRepoWithSymlinks(self, expect_cross_repo_cached=False):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'ext = use_extension("extension.bzl", "ext")',
            'use_repo(ext, "foo", "bar")',
        ],
    )
    # Create the external file outside the workspace so it's not treated as
    # a cross-repo symlink (workspace files go through _main redirect).
    abs_file = os.path.join(self._tests_root, 'abs_external')
    with open(abs_file, 'w') as f:
      f.write('Hello from abs!\n')
    abs_foo = abs_file.replace('\\', '/')
    self.ScratchFile(
        'extension.bzl',
        [
            'def _repo_foo_impl(ctx):',
            '    ctx.file("REPO.bazel")',
            '    ctx.file("data", "Hello from foo!\\n")',
            '    ctx.file("sub/data", "Hello from sub!\\n")',
            # Relative same-repo symlink (not touched by replanting)
            '    ctx.symlink("data", "sym_rel")',
            # Absolute same-repo symlink (replanted to relative before caching)
            '    ctx.symlink(ctx.path("data"), "sym_abs_self")',
            # Absolute same-repo symlink to a file in a subdirectory
            '    ctx.symlink(ctx.path("sub/data"), "sym_abs_sub")',
            # Absolute symlink outside of Bazel (not touched by replanting)
            f'    ctx.symlink("{abs_foo}", "sym_ext")',
            (
                '    ctx.file("BUILD", "exports_files([\'sym_rel\','
                " 'sym_abs_self', 'sym_abs_sub', 'sym_ext'])\")"
            ),
            '    return ctx.repo_metadata(reproducible=True)',
            'repo_foo = repository_rule(implementation=_repo_foo_impl)',
            '',
            'def _repo_bar_impl(ctx):',
            '    ctx.file("REPO.bazel")',
            '    ctx.file("data", "Hello from bar!\\n")',
            # Cross-repo symlink: prevents local caching on Unix
            '    ctx.symlink(ctx.path(Label("@foo//:data")), "sym_cross")',
            '    ctx.file("BUILD", "exports_files([\'data\', \'sym_cross\'])")',
            '    return ctx.repo_metadata(reproducible=True)',
            'repo_bar = repository_rule(implementation=_repo_bar_impl)',
            '',
            'def _ext_impl(ctx):',
            '    repo_foo(name="foo")',
            '    repo_bar(name="bar")',
            'ext = module_extension(implementation=_ext_impl)',
        ],
    )
    self.ScratchFile(
        'BUILD',
        [
            'genrule(',
            '  name = "print_paths",',
            (
                '  srcs = ["@foo//:sym_rel", "@foo//:sym_abs_self",'
                ' "@foo//:sym_abs_sub", "@foo//:sym_ext", "@bar//:sym_cross"],'
            ),
            '  outs = ["output.txt"],',
            '  cmd = "cat $(SRCS) > $@",',
            ')',
        ],
    )
    # First build: fetches and caches the repos.
    self.RunBazel(['build', '//:print_paths'])
    output = os.path.join(self._test_cwd, 'bazel-bin/output.txt')
    self.AssertFileContentContains(
        output,
        'Hello from foo!\nHello from foo!\nHello from sub!\nHello from abs!'
        '\nHello from foo!\n',
    )
    # Verify that foo (only same-repo symlinks) is cached.
    foo_dir = self.repoDir('foo')
    self.assertRepoCached(foo_dir)

    bar_dir = self.repoDir('bar')
    if expect_cross_repo_cached:
      self.assertRepoCached(bar_dir)
    else:
      self.assertRepoNotCached(bar_dir)

    # Copy the workspace to a new location and use a new output base to
    # verify that the cached same-repo symlinks are portable.
    new_wd = self._test_cwd + '/new'
    shutil.copytree(self._test_cwd, new_wd, symlinks=True)
    output_base = tempfile.mkdtemp(dir=self._tests_root)
    self.RunBazel(
        [
            f'--output_base={output_base}',
            'build',
            '//:print_paths',
            '--verbose_failures',
        ],
        cwd=new_wd,
    )
    output = os.path.join(new_wd, 'bazel-bin/output.txt')
    self.AssertFileContentContains(
        output,
        'Hello from foo!\nHello from foo!\nHello from sub!\nHello from abs!'
        '\nHello from foo!\n',
    )

  def testCachedRepoWithSymlinks(self):
    # On Windows without --windows_enable_symlinks, symlinks are just file
    # copies, so the cross-repo repo is still cached.
    # TODO: Ensure that symlinks that are created as copies are tracked for
    #  invalidation.
    self.doTestCachedRepoWithSymlinks(expect_cross_repo_cached=self.IsWindows())

  def testCachedRepoWithSymlinks_symlinksEnabledOnWindows(self):
    if not self.IsWindows():
      self.skipTest('This test is only relevant on Windows')
    self.ScratchFile(
        '.bazelrc',
        [
            'startup --windows_enable_symlinks',
        ],
        mode='a',
    )
    # With --windows_enable_symlinks, real symlinks are created and detected
    # by the replanting logic, so cross-repo symlinks prevent caching.
    self.doTestCachedRepoWithSymlinks(expect_cross_repo_cached=False)

  def testCachedRepoWithCopiedFiles(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile('data.txt', ['one'])
    self.ScratchFile('tool.sh', ['#!/bin/sh'], executable=True)
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "filegroup(name=\'haha\','
                " srcs=['data.txt', 'tool.sh'])\")"
            ),
            (
                '  rctx.copy(Label("@//:data.txt"), "data.txt", executable ='
                ' False)'
            ),
            '  rctx.copy(Label("@//:tool.sh"), "tool.sh")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    # Copies of files in the main repo don't prevent caching.
    repo_dir = self.repoDir('my_repo')
    self.assertRepoCached(repo_dir)
    self.assertFalse(os.path.islink(os.path.join(repo_dir, 'data.txt')))
    self.AssertFileContentContains(os.path.join(repo_dir, 'data.txt'), 'one')
    if not self.IsWindows():
      self.assertFalse(os.access(os.path.join(repo_dir, 'data.txt'), os.X_OK))
      self.assertTrue(os.access(os.path.join(repo_dir, 'tool.sh'), os.X_OK))

    # Change a copied file: not cached
    self.ScratchFile('data.txt', ['two'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    repo_dir = self.repoDir('my_repo')
    self.assertRepoCached(repo_dir)
    self.AssertFileContentContains(os.path.join(repo_dir, 'data.txt'), 'two')

    # Change back to the previous content: cached (even after expunging)
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('data.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.AssertFileContentContains(
        os.path.join(self.repoDir('my_repo'), 'data.txt'), 'one'
    )


  def scratchToolRepos(self):
    """Creates `//:tools`, whose select() branches each use another repo."""
    self.ScratchFile(
        'MODULE.bazel',
        [
            'tool = use_repo_rule("//:tool.bzl", "tool")',
            'tool(name = "host_tool")',
            'tool(name = "other_tool")',
        ],
    )
    self.ScratchFile(
        'tool.bzl',
        [
            'def _tool_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'f\', srcs=[\'name.txt\'],'
            ' visibility=[\'//visibility:public\'])")',
            '  rctx.file("name.txt", rctx.original_name)',
            '  return rctx.repo_metadata(reproducible=True)',
            'tool = repository_rule(_tool_impl)',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'config_setting(',
            '  name = "other",',
            '  values = {"compilation_mode": "dbg"},',
            ')',
            'filegroup(',
            '  name = "tools",',
            '  srcs = select({',
            '    ":other": ["@other_tool//:f"],',
            '    "//conditions:default": ["@host_tool//:f"],',
            '  }),',
            ')',
        ],
    )

  def toolEntries(self):
    """The cache entries of the repos of `scratchToolRepos` by repo name."""
    entries = {}
    for recorded_inputs in self.cacheEntries():
      name_file = os.path.join(
          recorded_inputs[: -len('.recorded_inputs')], 'name.txt'
      )
      name = self.readEntryFile(name_file)
      if name:
        entries[name] = recorded_inputs
    return entries

  def testQueryRefreshesOnlyTheEntriesOfReposThatABuildUses(self):
    self.scratchToolRepos()

    def entry_mtimes():
      return {
          name: os.path.getmtime(recorded_inputs)
          for name, recorded_inputs in self.toolEntries().items()
      }

    # The query fetches the repos of both select() branches.
    self.RunBazel(['query', 'deps(//:tools)'])
    self.RunBazel(['shutdown'])
    long_ago = 1000000000
    for recorded_inputs in self.cacheEntries():
      os.utime(recorded_inputs, (long_ago, long_ago))

    # A query in a new server gets both from the cache without refreshing them.
    self.RunBazel(['query', 'deps(//:tools)'])
    self.assertEqual(
        entry_mtimes(), {'host_tool': long_ago, 'other_tool': long_ago}
    )

    # A build in the same server refreshes only the repo it uses.
    self.RunBazel(['build', '//:tools'])
    mtimes = entry_mtimes()
    self.assertGreater(mtimes['host_tool'], long_ago)
    self.assertEqual(mtimes['other_tool'], long_ago)

  def testGc_collectsTheEntriesThatOnlyAQueryUsedAfterADay(self):
    self.scratchToolRepos()
    # The query fetches the repos of both select() branches, the build uses one.
    self.RunBazel(['query', 'deps(//:tools)'])
    self.RunBazel(['build', '//:tools'])
    self.RunBazel(['shutdown'])
    self.assertCountEqual(self.toolEntries(), ['host_tool', 'other_tool'])
    two_days_ago = time.time() - 2 * 24 * 60 * 60
    for recorded_inputs in self.toolEntries().values():
      os.utime(recorded_inputs, (two_days_ago, two_days_ago))

    self.ScratchFile('gc/MODULE.bazel')
    self.ScratchFile('gc/BUILD.bazel')
    self.CopyFile(self.Path('.bazelrc'), 'gc/.bazelrc')
    self.RunBazel(
        ['build', '--repo_contents_cache_gc_idle_delay=1ms', '//:all'],
        cwd=self.Path('gc'),
    )

    for _ in range(10):
      if 'other_tool' not in self.toolEntries():
        break
      time.sleep(0.5)
    self.assertCountEqual(self.toolEntries(), ['host_tool'])


  def testNextCommandFetchesTheEntriesCollectedBetweenCommands(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'tool = use_repo_rule("//:tool.bzl", "tool")',
            'tool(name = "host_tool")',
            'tool(name = "other_tool")',
        ],
    )
    self.ScratchFile(
        'tool.bzl',
        [
            'def _tool_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'f\', srcs=[\'name.txt\'],'
            ' visibility=[\'//visibility:public\'])")',
            '  rctx.file("name.txt", rctx.original_name)',
            '  print("FETCHED " + rctx.original_name)',
            '  return rctx.repo_metadata(reproducible=True)',
            'tool = repository_rule(_tool_impl)',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'config_setting(',
            '  name = "other",',
            '  values = {"compilation_mode": "dbg"},',
            ')',
            'filegroup(',
            '  name = "tools",',
            '  srcs = select({',
            '    ":other": ["@other_tool//:f"],',
            '    "//conditions:default": ["@host_tool//:f"],',
            '  }),',
            ')',
        ],
    )

    def entry_names():
      names = set()
      for recorded_inputs in self.cacheEntries():
        name_file = os.path.join(
            recorded_inputs[: -len('.recorded_inputs')], 'name.txt'
        )
        if os.path.isfile(name_file):
          with open(name_file) as f:
            names.add(f.read())
      return names

    self.RunBazel(['build', '//:tools'])
    # The query also fetches the repo of the other select() branch.
    self.RunBazel(['query', 'deps(//:tools)'])
    self.assertEqual(entry_names(), {'host_tool', 'other_tool'})

    # Between its commands, the server holds no entry, not even the one the
    # build uses.
    self.ScratchFile('gc/MODULE.bazel')
    self.ScratchFile('gc/BUILD.bazel')
    self.CopyFile(self.Path('.bazelrc'), 'gc/.bazelrc')
    self.RunBazel(
        [
            'build',
            '--repo_contents_cache_gc_max_age=1ms',
            '--repo_contents_cache_gc_idle_delay=1ms',
            '//:all',
        ],
        cwd=self.Path('gc'),
    )
    for _ in range(10):
      if not entry_names():
        break
      time.sleep(0.5)
    self.assertEqual(entry_names(), set())

    # The next command of the server fetches the collected repos again, without
    # relying on the check of files outside the workspace and output base.
    _, stdout, stderr = self.RunBazel([
        'query',
        '--noexperimental_check_external_other_files',
        'deps(//:tools)',
    ])
    stderr = '\n'.join(stderr)
    stdout = '\n'.join(stdout)
    self.assertIn('FETCHED host_tool', stderr)
    self.assertIn('FETCHED other_tool', stderr)
    self.assertIn('host_tool//:name.txt', stdout)
    self.assertIn('other_tool//:name.txt', stdout)
    self.assertEqual(entry_names(), {'host_tool', 'other_tool'})


if __name__ == '__main__':
  absltest.main()
