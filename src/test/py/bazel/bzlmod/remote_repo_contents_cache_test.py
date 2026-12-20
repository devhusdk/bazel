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
# pylint: disable=g-long-ternary
# pylint: disable=g-bad-todo

import glob
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
from absl.testing import absltest
from src.test.py.bazel import test_base

# Whether repos containing symlinks that point out of the repo can be added to
# the remote repo contents cache. If False, such repos are refetched instead of
# being restored from the cache.
# TODO(#30160): Flip to True once the overlay file system supports resolving
# symlinks across its backing file systems.
CROSS_REPO_SYMLINKS_CACHEABLE = False


class RemoteRepoContentsCacheTest(test_base.TestBase):

  def setUp(self):
    test_base.TestBase.setUp(self)
    self._worker_port = self.StartRemoteWorker()
    self.ScratchFile('.bazelrc', self.BazelrcLines())

  def tearDown(self):
    test_base.TestBase.tearDown(self)
    self.StopRemoteWorker()

  def BazelrcLines(self):
    """Returns the lines of the .bazelrc shared by all tests."""
    return [
        'startup --experimental_remote_repo_contents_cache',
        # Only use the remote repo contents cache.
        'common --repo_contents_cache=',
        'common --remote_cache=grpc://localhost:' + str(self._worker_port),
        'common --auth_enabled=false',
        'common --remote_timeout=3600s',
        'common --verbose_failures',
    ]

  def RepoDir(self, repo_name, cwd=None):
    _, stdout, _ = self.RunBazel(['info', 'output_base'], cwd=cwd)
    self.assertLen(stdout, 1)
    output_base = stdout[0].strip()

    _, stdout, _ = self.RunBazel(['mod', 'dump_repo_mapping', ''], cwd=cwd)
    self.assertLen(stdout, 1)
    mapping = json.loads(stdout[0])
    canonical_repo_name = mapping[repo_name]

    return output_base + '/external/' + canonical_repo_name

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

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After expunging: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After expunging, without using repo contents cache: not cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel([
        '--noexperimental_remote_repo_contents_cache',
        'build',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

  def testMaterializationPreservesExecutableBits(self):
    if self.IsWindows():
      self.skipTest('POSIX executable permissions')
    self.ScratchFile(
        'MODULE.bazel',
        [
            'source = use_repo_rule("//:repos.bzl", "source")',
            'source(name = "source")',
            'copy = use_repo_rule("//:repos.bzl", "copy")',
            'copy(name = "copy", data = "@source//:plain.txt")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repos.bzl',
        [
            'def _source(rctx):',
            (
                '  rctx.file("BUILD.bazel",'
                " \"exports_files(['plain.txt'])\\n"
                "filegroup(name='metadata_only')\")"
            ),
            '  rctx.file("plain.txt", "contents", executable=False)',
            '  rctx.file("run.sh", "contents", executable=True)',
            '  rctx.file("helper.bzl", "VALUE = 1", executable=False)',
            '  print("FETCHED SOURCE")',
            '  return rctx.repo_metadata(reproducible=True)',
            'source = repository_rule(_source)',
            'def _copy(rctx):',
            '  directory = rctx.path(rctx.attr.data).dirname',
            (
                '  result = rctx.execute(["cp", "-Rp", str(directory) + "/.",'
                ' "."])'
            ),
            '  if result.return_code:',
            '    fail(result.stderr)',
            '  return rctx.repo_metadata()',
            'copy = repository_rule(_copy, attrs={"data": attr.label()})',
        ],
    )
    source_dir = self.RepoDir('source')
    copy_dir = self.RepoDir('copy')

    def assert_modes():
      for directory in (source_dir, copy_dir):
        for name, executable in (
            ('plain.txt', False),
            ('run.sh', True),
            ('helper.bzl', False),
        ):
          with self.subTest(directory=directory, name=name):
            path = os.path.join(directory, name)
            self.assertEqual(bool(os.stat(path).st_mode & 0o111), executable)

    _, _, stderr = self.RunBazel(['build', '@copy//:metadata_only'])
    self.assertIn('FETCHED SOURCE', '\n'.join(stderr))
    assert_modes()

    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@source//:metadata_only'])
    self.assertNotIn('FETCHED SOURCE', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(source_dir, 'plain.txt')))
    self.assertFalse(
        os.stat(os.path.join(source_dir, 'helper.bzl')).st_mode & 0o111
    )

    _, _, stderr = self.RunBazel(['build', '@copy//:metadata_only'])
    self.assertNotIn('FETCHED SOURCE', '\n'.join(stderr))
    assert_modes()

    self.RunBazel(['shutdown'])
    _, _, stderr = self.RunBazel(['build', '@copy//:metadata_only'])
    self.assertNotIn('FETCHED SOURCE', '\n'.join(stderr))
    assert_modes()

  def testLocalRepoContentsCacheInteraction(self):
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

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    _, _, stderr = self.RunBazel([
        'build',
        '@my_repo//:haha',
        '--repo_contents_cache=' + repo_contents_cache,
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After expunging: cached, hits the local repo contents cache
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel([
        'build',
        '@my_repo//:haha',
        '--repo_contents_cache=' + repo_contents_cache,
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After cleaning out local repo contents cache: cached, hits the remote
    # cache
    self.RunBazel(['clean', '--expunge'])
    # Deleting the cache fails on Windows, so we just use a different directory.
    _, _, stderr = self.RunBazel([
        'build',
        '@my_repo//:haha',
        '--repo_contents_cache=' + repo_contents_cache + '2',
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After expunging, without using any repo contents cache: not cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel([
        '--noexperimental_remote_repo_contents_cache',
        'build',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

  def _MyRepoEntries(self, repo_contents_cache):
    """Returns the contents directories of the cache entries of my_repo."""
    return [
        os.path.join(root, name.removesuffix('.recorded_inputs'))
        for root, _, files in os.walk(repo_contents_cache)
        for name in files
        if name.endswith('.recorded_inputs')
        and os.path.exists(
            os.path.join(
                root, name.removesuffix('.recorded_inputs'), 'data.txt'
            )
        )
    ]

  def testUploadedRepoIsMovedIntoLocalRepoContentsCache(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo", python = %r)' % sys.executable,
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.file("data.txt", "data")',
            '  script = "import os; print(os.stat(\'data.txt\').st_ino)"',
            '  result = rctx.execute([rctx.attr.python, "-c", script])',
            '  rctx.file("inode.txt", result.stdout)',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl, attrs={"python": attr.string()})',
        ],
    )
    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    self.RunBazel([
        'build',
        '@my_repo//:haha',
        '--repo_contents_cache=' + repo_contents_cache,
    ])

    # The files are the ones the repo rule wrote rather than copies of them.
    [entry] = self._MyRepoEntries(repo_contents_cache)
    with open(os.path.join(entry, 'inode.txt')) as f:
      inode = int(f.read())
    self.assertEqual(os.stat(os.path.join(entry, 'data.txt')).st_ino, inode)

  def testRemoteHitSharedWithOtherOutputBases(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cp $< $@",',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "exports_files([\'data.txt\'])\\n'
                "filegroup(name='haha')\")"
            ),
            '  rctx.file("data.txt", "data")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.path(Label("@my_repo//:data.txt"))',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            'other_repo = repository_rule(_other_repo_impl)',
        ],
    )
    repo_name = os.path.basename(self.RepoDir('my_repo'))

    # Only the remote repo contents cache gets the repo.
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    output_base_a = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    output_base_b = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    repo_dir_a = os.path.join(output_base_a, 'external', repo_name)

    # The repo rule of another repo in output base A materializes the remote
    # hit in full, so the same command adds it to the local repo contents
    # cache. The server of A then exits, which loses nothing.
    _, _, stderr = self.RunBazel([
        '--output_base=' + output_base_a,
        'build',
        '//:gen',
        '@other//:haha',
        '--repo_contents_cache=' + repo_contents_cache,
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.RunBazel(['--output_base=' + output_base_a, 'shutdown'])
    self.assertFalse(os.path.islink(repo_dir_a))
    self.AssertFileContentContains(os.path.join(repo_dir_a, 'data.txt'), 'data')
    entries = self._MyRepoEntries(repo_contents_cache)
    self.assertLen(entries, 1)
    self.AssertFileContentContains(os.path.join(entries[0], 'data.txt'), 'data')
    data_inode_a = os.stat(os.path.join(repo_dir_a, 'data.txt')).st_ino

    # Output base B, in a server of its own, links that entry without the
    # remote cache.
    _, _, stderr = self.RunBazel([
        '--output_base=' + output_base_b,
        'build',
        '//:gen',
        '--repo_contents_cache=' + repo_contents_cache,
        '--remote_cache=',
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertEqual(self._MyRepoEntries(repo_contents_cache), entries)
    self.assertEqual(
        os.path.realpath(os.path.join(output_base_b, 'external', repo_name)),
        os.path.realpath(entries[0]),
    )

    # A, restarted, still uses its own complete copy, which it can't get from
    # the remote cache again.
    _, _, stderr = self.RunBazel([
        '--output_base=' + output_base_a,
        'build',
        '//:gen',
        '--repo_contents_cache=' + repo_contents_cache,
        '--remote_cache=',
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.islink(repo_dir_a))
    self.assertEqual(
        os.stat(os.path.join(repo_dir_a, 'data.txt')).st_ino, data_inode_a
    )

    self.RunBazel(['--output_base=' + output_base_a, 'shutdown'])
    self.RunBazel(['--output_base=' + output_base_b, 'shutdown'])

  def testRemoteHitStaysInMemoryUntilMaterialized(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cp $< $@",',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "exports_files([\'data.txt\'])\\n'
                "filegroup(name='haha')\")"
            ),
            '  rctx.file("data.txt", "data")',
            '  rctx.file("unread.txt", "unread")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    repo_name = os.path.basename(self.RepoDir('my_repo'))

    # Only the remote repo contents cache gets the repo, and the remote cache
    # the result of the action reading it.
    _, _, stderr = self.RunBazel(['build', '//:gen'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    output_base = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    repo_dir = os.path.join(output_base, 'external', repo_name)
    marker = os.path.join(output_base, 'external', '@%s.marker' % repo_name)

    def run(command, target):
      _, _, stderr = self.RunBazel([
          '--output_base=' + output_base,
          command,
          target,
          '--repo_contents_cache=' + repo_contents_cache,
      ])
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    def in_memory():
      return not self._MyRepoEntries(repo_contents_cache) and not os.path.exists(
          os.path.join(repo_dir, 'data.txt')
      )

    # Neither a query, nor an analysis of the repo's targets, nor an action
    # whose result comes from the remote cache reads its files from disk, so
    # the remote hit stays in memory.
    run('query', '@my_repo//:haha')
    self.assertTrue(in_memory())
    run('build', '@my_repo//:haha')
    self.assertTrue(in_memory())
    run('build', '//:gen')
    self.assertTrue(in_memory())
    self.assertFalse(os.path.exists(marker))

    # A new server injects the repo from the hit stored in the local repo
    # contents cache, which also holds the BUILD file that the query read.
    stored_hits = []
    for stored_hit in glob.glob(
        os.path.join(repo_contents_cache, '**', '*.remote_hit'),
        recursive=True,
    ):
      with open(stored_hit, 'rb') as f:
        stored_hits.append(f.read())
    self.assertTrue(
        any(b"filegroup(name='haha')" in stored_hit for stored_hit in stored_hits)
    )
    self.RunBazel(['--output_base=' + output_base, 'shutdown'])
    run('build', '//:gen')
    self.assertTrue(in_memory())

    # A local action reads a file of the repo, which only downloads that file.
    # The repo stays in memory, also for the next server.
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cat $< > $@ && echo changed >> $@",',
            ')',
        ],
    )
    run('build', '//:gen')
    self.AssertFileContentContains(os.path.join(repo_dir, 'data.txt'), 'data')
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'unread.txt')))
    self.assertFalse(os.path.exists(marker))
    self.assertEqual(self._MyRepoEntries(repo_contents_cache), [])
    self.RunBazel(['--output_base=' + output_base, 'shutdown'])
    run('build', '//:gen')
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'unread.txt')))
    self.assertFalse(os.path.exists(marker))
    self.assertEqual(self._MyRepoEntries(repo_contents_cache), [])

    self.RunBazel(['--output_base=' + output_base, 'shutdown'])

  def testReadRepoFileLinksDiskCacheEntry(self):
    if self.IsWindows():
      self.skipTest('Files of external repos are copied from the disk cache')
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cp $< $@",',
            # Runs the action in every output base, which reads the file.
            '    tags = ["no-cache"],',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "linked data", executable = False)',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    repo_name = os.path.basename(self.RepoDir('my_repo'))

    # Only the remote repo contents cache gets the repo.
    _, _, stderr = self.RunBazel(['build', '//:gen'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    digest = hashlib.sha256(b'linked data').hexdigest()
    disk_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    entry = os.path.join(disk_cache, 'cas', digest[:2], digest)
    output_base_a = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    output_base_b = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])

    def build(output_base):
      _, _, stderr = self.RunBazel([
          '--output_base=' + output_base,
          'build',
          '//:gen',
          '--disk_cache=' + disk_cache,
      ])
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
      return os.path.join(output_base, 'external', repo_name, 'data.txt')

    # The action reads the file, which is downloaded into the disk cache and
    # linked from there, so that it is stored once.
    data_a = build(output_base_a)
    self.AssertFileContentContains(data_a, 'linked data')
    self.assertEqual(os.stat(data_a).st_ino, os.stat(entry).st_ino)
    self.assertEqual(os.stat(entry).st_nlink, 2)
    self.assertEqual(os.stat(entry).st_mode & 0o7777, 0o444)

    # Another output base links the same entry, without a download: the
    # remote cache only has corrupted contents now, which a download would
    # reject.
    remote_blob = os.path.join(self._cas_path, 'cas', digest[:2], digest)
    os.chmod(remote_blob, 0o644)
    with open(remote_blob, 'wb') as f:
      f.write(b'XXXXXX data')
    data_b = build(output_base_b)
    self.assertEqual(os.stat(data_b).st_ino, os.stat(entry).st_ino)
    self.assertEqual(os.stat(entry).st_nlink, 3)

    # A new server links the entry again when an action reads the file.
    self.RunBazel(['--output_base=' + output_base_b, 'shutdown'])
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cat $< > $@",',
            '    tags = ["no-cache"],',
            ')',
        ],
    )
    build(output_base_b)
    self.assertEqual(os.stat(data_b).st_ino, os.stat(entry).st_ino)
    self.assertEqual(os.stat(entry).st_nlink, 3)

    # The files can't be written to, which would change the entry.
    if os.geteuid() != 0:
      with self.assertRaises(PermissionError):
        with open(data_a, 'w') as f:
          f.write('changed')
    with open(entry, 'rb') as f:
      self.assertEqual(f.read(), b'linked data')

    # Deleting an output base leaves the entry intact.
    self.RunBazel(['--output_base=' + output_base_a, 'clean', '--expunge'])
    self.assertEqual(os.stat(entry).st_nlink, 2)
    with open(entry, 'rb') as f:
      self.assertEqual(f.read(), b'linked data')

    self.RunBazel(['--output_base=' + output_base_b, 'shutdown'])

  def _SetUpLinkedRepoFile(self, extra_module_lines=(), extra_flags=()):
    """Sets up a fresh output base in which an action read links a file.

    Returns:
      The Bazel startup and command flags, the canonical name of the repo, the
      path of the linked file and that of the disk cache entry it links.
    """
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ]
        + list(extra_module_lines),
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cp $< $@",',
            # Runs the action, which reads the file, despite the remote cache.
            '    tags = ["no-cache"],',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "linked data", executable = False)',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    repo_name = os.path.basename(self.RepoDir('my_repo'))

    # Only the remote repo contents cache gets the repo.
    _, _, stderr = self.RunBazel(['build', '//:gen'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    digest = hashlib.sha256(b'linked data').hexdigest()
    disk_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    entry = os.path.join(disk_cache, 'cas', digest[:2], digest)
    output_base = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    flags = ['--output_base=' + output_base]
    command_flags = ['--disk_cache=' + disk_cache] + list(extra_flags)
    _, _, stderr = self.RunBazel(flags + ['build', '//:gen'] + command_flags)
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    data = os.path.join(output_base, 'external', repo_name, 'data.txt')
    self.assertEqual(os.stat(data).st_ino, os.stat(entry).st_ino)
    return flags, command_flags, repo_name, data, entry

  def testMaterializedRepoDoesNotLinkDiskCacheEntry(self):
    if self.IsWindows():
      self.skipTest('Files of external repos are copied from the disk cache')
    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    flags, command_flags, _, data, entry = self._SetUpLinkedRepoFile(
        [
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other")',
        ],
        ['--repo_contents_cache=' + repo_contents_cache],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.path(Label("@my_repo//:data.txt"))',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            'other_repo = repository_rule(_other_repo_impl)',
        ],
    )

    # The repo rule of another repo materializes the repo in full, which may
    # read and change it natively, so its files must not share the entry. This
    # includes the file the action read before.
    _, _, stderr = self.RunBazel(
        flags + ['build', '@other//:haha'] + command_flags
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.AssertFileContentContains(data, 'linked data')
    self.assertNotEqual(os.stat(data).st_ino, os.stat(entry).st_ino)
    self.assertEqual(os.stat(entry).st_nlink, 1)
    # The repo is shared through the local repo contents cache instead.
    self.assertLen(self._MyRepoEntries(repo_contents_cache), 1)

    self.RunBazel(flags + ['shutdown'])

  def testVendoredRepoDoesNotLinkDiskCacheEntry(self):
    if self.IsWindows():
      self.skipTest('Files of external repos are copied from the disk cache')
    flags, command_flags, repo_name, _, entry = self._SetUpLinkedRepoFile()

    # Vendoring moves the materialized repo into the workspace, where it is
    # meant to be edited, which must not change the entry.
    self.RunBazel(
        flags
        + ['vendor', '--vendor_dir=vendor', '--repo=@@' + repo_name]
        + command_flags
    )
    vendored = self.Path('vendor/%s/data.txt' % repo_name)
    self.assertEqual(os.stat(vendored).st_nlink, 1)
    self.assertEqual(os.stat(entry).st_nlink, 1)
    os.chmod(vendored, 0o644)
    with open(vendored, 'w') as f:
      f.write('edited data')
    with open(entry, 'rb') as f:
      self.assertEqual(f.read(), b'linked data')

    self.RunBazel(flags + ['shutdown'])

  def testRemoteHitMaterializedByRepoRuleSharedWithOtherOutputBases(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.file("data.txt", "data")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.path(Label("@my_repo//:data.txt"))',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            'other_repo = repository_rule(_other_repo_impl)',
        ],
    )
    repo_name = os.path.basename(self.RepoDir('my_repo'))

    # Only the remote repo contents cache gets the repo.
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    output_base = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    repo_dir = os.path.join(output_base, 'external', repo_name)

    # The repo rule of another repo materializes the remote hit in full, which
    # adds it to the local repo contents cache too.
    _, _, stderr = self.RunBazel([
        '--output_base=' + output_base,
        'build',
        '@other//:haha',
        '--repo_contents_cache=' + repo_contents_cache,
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.islink(repo_dir))
    self.AssertFileContentContains(os.path.join(repo_dir, 'data.txt'), 'data')
    self.assertLen(self._MyRepoEntries(repo_contents_cache), 1)

    self.RunBazel(['--output_base=' + output_base, 'shutdown'])

  def testRemoteHitInMemoryKeepsAMarkerCopyBesideTheExternalDirectory(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile('input.txt', ['input'])
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "exports_files([\'data.txt\'])\\n'
                "filegroup(name='haha')\")"
            ),
            '  rctx.file("data.txt", rctx.read(Label("//:input.txt")))',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.path(Label("@my_repo//:data.txt"))',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            'other_repo = repository_rule(_other_repo_impl)',
        ],
    )
    repo_name = os.path.basename(self.RepoDir('my_repo'))

    # Only the remote repo contents cache gets the repo.
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    repo_contents_cache = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    output_base = tempfile.mkdtemp(dir=os.environ['TEST_TMPDIR'])
    repo_dir = os.path.join(output_base, 'external', repo_name)
    marker = os.path.join(output_base, 'external', '@%s.marker' % repo_name)
    in_memory_marker = os.path.join(
        output_base, 'remote_repo_markers', repo_name
    )

    def run(command, target='@my_repo//:haha'):
      _, _, stderr = self.RunBazel([
          '--output_base=' + output_base,
          command,
          target,
          '--repo_contents_cache=' + repo_contents_cache,
      ])
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # A query keeps the hit in memory: the repo directory holds only prefetched
    # files and has no marker file, but the copy names the repo's inputs.
    run('query')
    self.assertFalse(os.path.islink(repo_dir))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    self.assertFalse(os.path.exists(marker))
    self.AssertFileContentContains(in_memory_marker, 'FILE:@@//input.txt ')

    # Materializing the hit for the repo rule of another repo drops the copy:
    # the repo now has a marker file of its own.
    run('build', '@other//:haha')
    self.assertFalse(os.path.islink(repo_dir))
    self.AssertFileContentContains(marker, 'FILE:@@//input.txt ')
    self.assertFalse(os.path.exists(in_memory_marker))

    self.RunBazel(['--output_base=' + output_base, 'shutdown'])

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

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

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
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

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
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

  def testNotCachedWhenRecordedInputsChange_dynamicDep(self):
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
            '  rctx.watch(Label("@//:data file.txt"))',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    self.ScratchFile('data file.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Change recorded inputs: not cached
    self.ScratchFile('data file.txt', ['two'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Change back to previous recorded inputs: cached (even after expunging)
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('data file.txt', ['one'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

  def testNotCachedWhenRecordedInputsChange_staticDep(self):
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
            '  rctx.os.environ.get("LOLOL")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl, environ = ["LOLOL"])',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], env_add={'LOLOL': 'lol'}
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Change recorded inputs: not cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], env_add={'LOLOL': 'kek'}
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Change back to previous recorded inputs: cached (even after expunging)
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], env_add={'LOLOL': 'lol'}
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

  def testRecordedInputs_differentValues(self):
    platform_file = self.ScratchFile('platform.txt')

    self.ScratchFile(
        'MODULE.bazel',
        [
            (
                'platform_dependent_repo ='
                ' use_repo_rule("//:platform_dependent_repo.bzl",'
                ' "platform_dependent_repo")'
            ),
            'platform_dependent_repo(name = "platform_dependent_repo")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '  name = "show_platform",',
            '  outs = ["platform.txt"],',
            '  cmd = "cat $(location @my_repo//:data.txt) > $@",',
            '  srcs = ["@my_repo//:data.txt"],',
            ')',
        ],
    )
    self.ScratchFile(
        'platform_dependent_repo.bzl',
        [
            'def _platform_dependent_repo_impl(rctx):',
            '  rctx.file("BUILD")',
            '  print("DETERMINING PLATFORM")',
            '  platform = rctx.read(rctx.path("%s"))'
            % platform_file.replace('\\', '\\\\'),
            '  rctx.file("data.txt", platform)',
            (
                'platform_dependent_repo ='
                ' repository_rule(_platform_dependent_repo_impl)'
            ),
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            (
                '  platform ='
                ' rctx.read(Label("@platform_dependent_repo//:data.txt"))'
            ),
            '  print("JUST FETCHED ON " + platform)',
            '  rctx.file("data.txt", platform)',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch on Linux: not cached
    self.ScratchFile('platform.txt', ['Linux'])
    _, _, stderr = self.RunBazel(['build', '//:show_platform'])
    self.assertIn('DETERMINING PLATFORM', '\n'.join(stderr))
    self.assertIn('JUST FETCHED ON Linux', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/platform.txt')) as f:
      self.assertEqual(f.read().strip(), 'Linux')

    # First fetch on macOS: not cached
    self.ScratchFile('platform.txt', ['macOS'])
    _, _, stderr = self.RunBazel(['build', '//:show_platform'])
    self.assertIn('DETERMINING PLATFORM', '\n'.join(stderr))
    self.assertIn('JUST FETCHED ON macOS', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/platform.txt')) as f:
      self.assertEqual(f.read().strip(), 'macOS')

    # Second fetch on Linux: cached
    self.ScratchFile('platform.txt', ['Linux'])
    _, _, stderr = self.RunBazel(['build', '//:show_platform'])
    self.assertIn('DETERMINING PLATFORM', '\n'.join(stderr))
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/platform.txt')) as f:
      self.assertEqual(f.read().strip(), 'Linux')

    # Second fetch on macOS: cached
    self.ScratchFile('platform.txt', ['macOS'])
    _, _, stderr = self.RunBazel(['build', '//:show_platform'])
    self.assertIn('DETERMINING PLATFORM', '\n'.join(stderr))
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/platform.txt')) as f:
      self.assertEqual(f.read().strip(), 'macOS')

  def testRecordedInputs_labelWithSpace(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel', ['exports_files(["input with space.txt"])'])
    self.ScratchFile('input with space.txt', ['input'])
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            (
                '  rctx.file("data.txt", rctx.read(Label("//:input with'
                ' space.txt")))'
            ),
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # The recorded input with a space in its name is found in the cache.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testRecordedInputs_lostBatch(self):
    # An intermediate cache entry stores its batches of recorded inputs as
    # stdout. A cache that doesn't check stdout when serving an action result
    # can return the entry after evicting that blob, which must not keep the
    # entry from being rewritten.
    self.StopRemoteWorker()
    self._worker_port = self.StartRemoteWorker(
        ['--noaction_cache_integrity_check']
    )
    self.ScratchFile('.bazelrc', self.BazelrcLines())
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel', ['exports_files(["input.txt"])'])
    self.ScratchFile('input.txt', ['input'])
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", rctx.read(Label("//:input.txt")))',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # The repo is refetched after its batch of recorded inputs is lost.
    self.DeleteCasEntry(b'FILE:@@//input.txt\n')
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # The refetch rewrote the entry, so it is found after expunging.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testRecordedInputs_missingRepoMapping(self):
    # Constructing a Label with an apparent repo name that isn't mapped records
    # the missing mapping, which must validate as missing when the repo is
    # looked up again.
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
            '  unused = Label("@optional_missing//:unused")',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "data")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # The marker file is still valid after a restart of the server.
    self.RunBazel(['shutdown'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # The cache entry is found after expunging.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testRecordedInputs_differentInputs(self):
    platform_file = self.ScratchFile('platform.txt')

    self.ScratchFile(
        'MODULE.bazel',
        [
            (
                'platform_dependent_binary ='
                ' use_repo_rule("//:platform_dependent_binary.bzl",'
                ' "platform_dependent_binary")'
            ),
            'platform_dependent_binary(name = "platform_dependent_binary")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '  name = "show_data",',
            '  outs = ["data.txt"],',
            '  cmd = "cat $(location @my_repo//:data.txt) > $@",',
            '  srcs = ["@my_repo//:data.txt"],',
            ')',
        ],
    )
    self.ScratchFile(
        'platform_dependent_binary.bzl',
        [
            'def _platform_dependent_binary_impl(rctx):',
            '  rctx.file("BUILD")',
            '  platform = rctx.read(rctx.path("%s")).strip()'
            % platform_file.replace('\\', '\\\\'),
            '  print("DETERMINED PLATFORM (%s)" % platform)',
            '  if platform == "Windows":',
            '    rctx.file("binary.exe", "PE")',
            '  else:',
            '    rctx.file("binary.sh", "ELF")',
            (
                'platform_dependent_binary ='
                ' repository_rule(_platform_dependent_binary_impl)'
            ),
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            # Simulate a uname -s by reading from a file instead of using
            # rctx.execute (more complex to mock) or rctx.os.name (which may be
            # tracked as an input in the future, making this test vacuous).
            '  platform = rctx.read(rctx.path("%s"), watch = "no").strip()'
            % platform_file.replace('\\', '\\\\'),
            '  ext = ".exe" if platform == "Windows" else ".sh"',
            # Simulate rctx.execute with a watched binary.
            (
                '  out = rctx.read(Label("@platform_dependent_binary//:binary"'
                ' + ext))'
            ),
            '  rctx.file("data.txt", out)',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch on Linux: not cached
    self.ScratchFile('platform.txt', ['Linux'])
    _, _, stderr = self.RunBazel(['build', '//:show_data'])
    self.assertIn('DETERMINED PLATFORM (Linux)', '\n'.join(stderr))
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/data.txt')) as f:
      self.assertEqual(f.read().strip(), 'ELF')

    # First fetch on Windows: not cached
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('platform.txt', ['Windows'])
    _, _, stderr = self.RunBazel(['build', '//:show_data'])
    self.assertIn('DETERMINED PLATFORM (Windows)', '\n'.join(stderr))
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/data.txt')) as f:
      self.assertEqual(f.read().strip(), 'PE')

    # Second fetch on Linux: cached
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('platform.txt', ['Linux'])
    _, _, stderr = self.RunBazel(['build', '//:show_data'])
    self.assertIn('DETERMINED PLATFORM (Linux)', '\n'.join(stderr))
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/data.txt')) as f:
      self.assertEqual(f.read().strip(), 'ELF')

    # Second fetch on Windows: cached
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('platform.txt', ['Windows'])
    _, _, stderr = self.RunBazel(['build', '//:show_data'])
    self.assertIn('DETERMINED PLATFORM (Windows)', '\n'.join(stderr))
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(self.Path('bazel-bin/data.txt')) as f:
      self.assertEqual(f.read().strip(), 'PE')

  def testNoThrashingBetweenWorkspaces(self):
    module_bazel_lines = [
        'repo = use_repo_rule("//:repo.bzl", "repo")',
        'repo(name = "my_repo")',
    ]
    repo_bzl_lines = [
        'def _repo_impl(rctx):',
        '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
        '  rctx.os.environ.get("LOLOL")',
        '  print("JUST FETCHED")',
        '  return rctx.repo_metadata(reproducible=True)',
        'repo = repository_rule(_repo_impl, environ = ["LOLOL"])',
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

    repo_dir_a = self.RepoDir('my_repo', cwd=dir_a)
    repo_dir_b = self.RepoDir('my_repo', cwd=dir_b)

    # First fetch in A: not cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], cwd=dir_a, env_add={'LOLOL': 'lol'}
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir_a, 'BUILD')))

    # Fetch in B (with same env variable): cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], cwd=dir_b, env_add={'LOLOL': 'lol'}
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir_b, 'BUILD')))

    # Change env variable: not cached
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], cwd=dir_b, env_add={'LOLOL': 'rofl'}
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir_b, 'BUILD')))

    # Building A again even after expunging: cached
    self.RunBazel(['clean', '--expunge'], cwd=dir_a)
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha'], cwd=dir_a, env_add={'LOLOL': 'rofl'}
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir_a, 'BUILD')))

  def testLostRemoteFile_noServerIntegrityCheck_materializedByOtherRepoRule(
      self,
  ):
    # Regression test for https://github.com/bazelbuild/bazel/issues/30218:
    # A remote cache that doesn't check the integrity of action results serves
    # the cache entry of a repo whose files it has lost. rctx.path on a label
    # materializes the entire repo, which can't recover from a lost file, so
    # the repo has to be fetched again instead of being retrieved from the
    # cache.
    self.StopRemoteWorker()
    self._worker_port = self.StartRemoteWorker(
        ['--noaction_cache_integrity_check']
    )
    self.ScratchFile(
        '.bazelrc',
        [
            'startup --experimental_remote_repo_contents_cache',
            'common --repo_contents_cache=',
            'common --remote_cache=grpc://localhost:' + str(self._worker_port),
            'common --auth_enabled=false',
            'common --remote_timeout=3600s',
            'common --verbose_failures',
        ],
    )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'reader = use_repo_rule("//:reader.bzl", "reader")',
            'reader(name = "reader")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "lost data")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # Not reproducible, so it runs again after every expunge.
    self.ScratchFile(
        'reader.bzl',
        [
            'def _reader_impl(rctx):',
            '  path = rctx.path(Label("@my_repo//:data.txt"))',
            '  print("READ: " + rctx.read(path))',
            '  rctx.file("BUILD", "filegroup(name=\'reader\')")',
            'reader = repository_rule(_reader_impl)',
        ],
    )
    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@reader'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertIn('READ: lost data', stderr)

    # After expunging: cached, but data.txt has been lost.
    self.RunBazel(['clean', '--expunge'])
    self.DeleteCasEntry(b'lost data')
    _, _, stderr = self.RunBazel(['build', '@reader'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertIn('READ: lost data', stderr)
    self.assertNotIn('Failed to materialize remote repo', stderr)
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))

    # The fetch uploaded data.txt again, so the cache entry is usable.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@reader'])
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertIn('READ: lost data', stderr)

  def testAccessFromOtherRepo_read(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other", build_file = "@my_repo//:BUILD")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            # Verify that directories are materialized correctly.
            '  rctx.file("subdir/file.txt", "hello")',
            '  rctx.file("subdir/empty_dir/.keep")',
            '  rctx.delete("subdir/empty_dir/.keep")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.file("BUILD", rctx.read(rctx.path(rctx.attr.build_file)))',
            '  return rctx.repo_metadata()',
            (
                'other_repo = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label()})'
            ),
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    other_repo_dir = self.RepoDir('other')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After expunging: fetch my_repo only, not materialized
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'subdir')))

    # Fetch other: my_repo materialized
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(other_repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'subdir/file.txt')))
    with open(os.path.join(repo_dir, 'subdir/file.txt')) as f:
      self.assertEqual(f.read(), 'hello')
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'subdir/empty_dir')))

    # Materialized repo is not refetched after a shutdown
    self.RunBazel(['shutdown'])
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(other_repo_dir, 'BUILD')))

  def testAccessFromOtherRepo_withoutRemoteCache(self):
    # Regression test for a crash when a command that doesn't configure a remote
    # cache accesses a repo that a previous cached build injected into the
    # in-memory overlay file system but didn't materialize to disk: the
    # in-memory contents can't be served, so such repos must be re-fetched
    # from scratch.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other", build_file = "@my_repo//:BUILD")',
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
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.file("BUILD", rctx.read(rctx.path(rctx.attr.build_file)))',
            '  return rctx.repo_metadata()',
            (
                'other_repo = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label()})'
            ),
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # Populate the cache: my_repo is materialized as a side effect of fetching
    # other, which reads my_repo's BUILD file.
    self.RunBazel(['build', '@other//:haha'])

    # After expunging, fetch my_repo only: it is injected from the cache but not
    # materialized to disk and kept in memory for subsequent commands.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Access my_repo from a command without a remote cache (same server). Its
    # in-memory contents can't be served, so it must be re-fetched from scratch.
    _, _, stderr = self.RunBazel(['build', '@other//:haha', '--remote_cache='])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

  def testActionInput_withoutRemoteCache(self):
    # Like testAccessFromOtherRepo_withoutRemoteCache, but the in-memory repo is
    # accessed as a source file consumed by an action (which goes through the
    # file system's getInputStream) rather than via ctx.path()/materialization.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@my_repo//:data.txt"],',
            '    outs = ["out.txt"],',
            '    cmd = "cp $< $@",',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("data.txt", "from my_repo")',
            (
                '  rctx.file("BUILD", "exports_files([\'data.txt\'])\\n'
                "filegroup(name='haha')\")"
            ),
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # Populate the cache by building the genrule, which reads my_repo's
    # data.txt.
    self.RunBazel(['build', '//:gen'])

    # After expunging, fetch my_repo without reading data.txt: it is injected
    # from the cache but not materialized to disk and kept in memory.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'data.txt')))

    # Build the genrule from a command without a remote cache (same server). The
    # action input lives only in memory and can't be served, so my_repo must be
    # re-fetched from scratch.
    _, _, stderr = self.RunBazel(['build', '//:gen', '--remote_cache='])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))

  def testAccessFromOtherRepo_symlink(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other", build_file = "@my_repo//:BUILD")',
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
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.symlink(rctx.path(rctx.attr.build_file), "BUILD")',
            '  return rctx.repo_metadata()',
            (
                'other_repo = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label()})'
            ),
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    other_repo_dir = self.RepoDir('other')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # After expunging: fetch my_repo only, not materialized
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Fetch other: my_repo materialized
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(other_repo_dir, 'BUILD')))

    # Materialized repo is not refetched after a shutdown
    self.RunBazel(['shutdown'])
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(other_repo_dir, 'BUILD')))

  def testGlobThroughSymlinkFromUpToDateRepoIntoInMemoryRepo(self):
    # A repo that is up to date on disk can hold an absolute symlink into a
    # repo that is only held in memory, e.g. after the latter's directory has
    # been lost to a garbage collection of the local repo contents cache. The
    # former isn't refetched, so nothing materializes the latter, and both its
    # glob and actions must still see all files of the in-memory repo through
    # the symlink.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other", lib = "@my_repo//:lib/libfoo.so")',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'genrule(',
            '    name = "gen",',
            '    srcs = ["@other//:libs"],',
            '    outs = ["out.txt"],',
            '    cmd = "cat $(SRCS) > $@",',
            '    tags = ["no-cache"],',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'lib/libfoo.so\'])")',
            '  rctx.file("lib/libfoo.so", "foo")',
            '  rctx.file("lib/sub/libbar.so.1", "bar")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            '  rctx.symlink(rctx.path(rctx.attr.lib).dirname, "linked_lib")',
            (
                '  rctx.file("BUILD", "filegroup(name=\'libs\','
                " srcs=glob(['linked_lib/**/*.so*']),"
                " visibility=['//visibility:public'])\")"
            ),
            '  return rctx.repo_metadata()',
            (
                'other_repo = repository_rule(_other_repo_impl,'
                ' attrs={"lib": attr.label()})'
            ),
        ],
    )
    repo_dir = self.RepoDir('my_repo')
    marker = os.path.join(
        os.path.dirname(repo_dir), '@%s.marker' % os.path.basename(repo_dir)
    )
    expected_libs = [
        '@other//:linked_lib/libfoo.so',
        '@other//:linked_lib/sub/libbar.so.1',
    ]

    # Fetching other materializes my_repo, which is also uploaded.
    _, stdout, stderr = self.RunBazel(
        ['query', 'labels(srcs, @other//:libs)']
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertEqual(sorted(stdout), expected_libs)

    # Lose my_repo on disk, e.g. to a garbage collection of the local repo
    # contents cache, but keep other, which stays up to date.
    self.RunBazel(['shutdown'])
    for root, dirs, _ in os.walk(repo_dir):
      for d in dirs:
        os.chmod(os.path.join(root, d), 0o755)
    os.chmod(repo_dir, 0o755)
    shutil.rmtree(repo_dir)
    os.remove(marker)

    # my_repo is a remote hit held in memory and other isn't refetched, yet
    # its glob sees the files of my_repo without materializing them.
    _, stdout, stderr = self.RunBazel(
        ['query', 'labels(srcs, @other//:libs)']
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertEqual(sorted(stdout), expected_libs)
    _, _, stderr = self.RunBazel(['build', '--nobuild', '@other//:libs'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'lib/libfoo.so')))

    # A local action reads the files through the symlink.
    self.RunBazel(['build', '//:gen'])
    self.AssertFileContentContains(
        self.Path('bazel-bin/out.txt'), 'foobar'
    )

  def testUseRepoFileInBuildRule_actionUsesCache(self):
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

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(self.Path('bazel-bin/main/out.txt')))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

    # After expunging: repo and build action cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(self.Path('bazel-bin/main/out.txt')))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

  def do_testUseRepoFileInBuildRule_actionDoesNotUseCache(
      self, extra_flags=None
  ):
    if extra_flags is None:
      extra_flags = []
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
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '//main:use_data'] + extra_flags)
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    self.assertTrue(os.path.exists(self.Path('bazel-bin/main/out.txt')))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

    # After expunging: repo and build action cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_data'] + extra_flags)
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    self.assertTrue(os.path.exists(self.Path('bazel-bin/main/out.txt')))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

  def testUseRepoFileInBuildRule_actionDoesNotUseCache(self):
    self.do_testUseRepoFileInBuildRule_actionDoesNotUseCache()

  def testUseRepoFileInBuildRule_actionDoesNotUseCache_withExplicitSandboxBase(
      self,
  ):
    tmpdir = self.ScratchDir('sandbox_base')
    self.do_testUseRepoFileInBuildRule_actionDoesNotUseCache(
        extra_flags=['--sandbox_base=' + tmpdir]
    )

  def testUseSourceDirectoryInBuildRule_actionDoesNotUseCache(self):
    # Regression test for https://github.com/bazelbuild/bazel/issues/30217.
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
                '  rctx.file("BUILD", "filegroup(name=\'sysroot_dir\','
                " srcs=['sysroot'], visibility=['//visibility:public'])\")"
            ),
            '  rctx.file("sysroot/include/data.txt", "source-directory-data")',
            # Verify that empty directories are materialized correctly.
            '  rctx.file("sysroot/empty_dir/.keep")',
            '  rctx.delete("sysroot/empty_dir/.keep")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "read_source_directory",',
            '  srcs = ["@my_repo//:sysroot_dir"],',
            '  outs = ["out.txt"],',
            (
                '  cmd = "cat $(location @my_repo//:sysroot_dir)/include/'
                'data.txt > $@",'
            ),
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    out = self.Path('bazel-bin/main/out.txt')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '//main:read_source_directory'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(out) as f:
      self.assertEqual(f.read(), 'source-directory-data')

    # After expunging: the repo is a remote cache hit and is not fully
    # materialized, but the no-cache action still runs locally and must be able
    # to read the files below the source directory it depends on.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:read_source_directory'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'sysroot/include/data.txt'))
    )
    self.assertTrue(os.path.isdir(os.path.join(repo_dir, 'sysroot/empty_dir')))
    with open(out) as f:
      self.assertEqual(f.read(), 'source-directory-data')

  def testUseCachedRepositorySourceDirectoryInRemoteAction(self):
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
                '  rctx.file("BUILD", "filegroup(name=\'sysroot\','
                " srcs=['.'], visibility=['//visibility:public'])\")"
            ),
            '  rctx.file("include/data.txt", "source-directory-data")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "read_source_directory",',
            '  srcs = ["@my_repo//:sysroot"],',
            '  outs = ["out.txt"],',
            (
                '  cmd = "cat $(location @my_repo//:sysroot)/include/data.txt >'
                ' $@",'
            ),
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    # Populate the repository cache without caching the action.
    _, _, stderr = self.RunBazel(['query', '@my_repo//:sysroot'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.RunBazel(['clean', '--expunge'])

    _, _, stderr = self.RunBazel([
        'build',
        '//main:read_source_directory',
        '--spawn_strategy=remote',
        '--remote_executor=grpc://localhost:' + str(self._worker_port),
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'include/data.txt')))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'source-directory-data')

  def testUseSourceDirectoryWithSymlinksInBuildRule_actionDoesNotUseCache(
      self,
  ):
    # Regression test for https://github.com/bazelbuild/bazel/issues/30217 with
    # symlinks below the source directory that point out of it, at a file and a
    # directory that are not themselves inputs of the action.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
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
                '  rctx.file("BUILD", "filegroup(name=\'sysroot_dir\','
                " srcs=['sysroot'], visibility=['//visibility:public'])\")"
            ),
            '  rctx.file("shared/data.txt", "shared-data\\n")',
            '  rctx.file("shared/dir/nested.txt", "nested-data\\n")',
            '  rctx.symlink("shared/data.txt", "sysroot/link_to_file.txt")',
            '  rctx.symlink("shared/dir", "sysroot/link_to_dir")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "read_source_directory",',
            '  srcs = ["@my_repo//:sysroot_dir"],',
            '  outs = ["out.txt"],',
            (
                '  cmd = "cat $(location @my_repo//:sysroot_dir)/'
                'link_to_file.txt $(location @my_repo//:sysroot_dir)/'
                'link_to_dir/nested.txt > $@",'
            ),
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    out = self.Path('bazel-bin/main/out.txt')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '//main:read_source_directory'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(out) as f:
      self.assertEqual(f.read(), 'shared-data\nnested-data\n')

    # After expunging: the repo is a remote cache hit and is not fully
    # materialized, but the no-cache action still runs locally and must be able
    # to read all files reachable through the source directory it depends on,
    # including via symlinks that point out of it.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:read_source_directory'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(
        os.path.islink(os.path.join(repo_dir, 'sysroot/link_to_file.txt'))
    )
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'shared/data.txt')))
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'shared/dir/nested.txt'))
    )
    with open(out) as f:
      self.assertEqual(f.read(), 'shared-data\nnested-data\n')

  def testUseSourceDirectoryAndFileInputsInBuildRule_actionsDoNotUseCache(
      self,
  ):
    # A source directory input can overlap with regular source file inputs of
    # other actions (e.g. via glob). Both are materialized out of the remote
    # repo contents cache in the same build, through subtree materialization
    # and per-file prefetching respectively, and must not conflict.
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
                '  rctx.file("BUILD", "filegroup(name=\'sysroot_dir\','
                " srcs=['sysroot'], visibility=['//visibility:public'])\\n"
                "exports_files(glob(['sysroot/**']))\")"
            ),
            (
                '  rctx.file("sysroot/include/data.txt",'
                ' "source-directory-data\\n")'
            ),
            '  rctx.file("sysroot/include/other.txt", "file-input-data\\n")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "read_source_directory",',
            '  srcs = ["@my_repo//:sysroot_dir"],',
            '  outs = ["dir_out.txt"],',
            (
                '  cmd = "cat $(location @my_repo//:sysroot_dir)/include/'
                'data.txt $(location @my_repo//:sysroot_dir)/include/'
                'other.txt > $@",'
            ),
            '  tags = ["no-cache"],',
            ')',
            'genrule(',
            '  name = "read_files",',
            (
                '  srcs = ["@my_repo//:sysroot/include/data.txt",'
                ' "@my_repo//:sysroot/include/other.txt"],'
            ),
            '  outs = ["files_out.txt"],',
            (
                '  cmd = "cat $(location @my_repo//:sysroot/include/data.txt)'
                ' $(location @my_repo//:sysroot/include/other.txt) > $@",'
            ),
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    dir_out = self.Path('bazel-bin/main/dir_out.txt')
    files_out = self.Path('bazel-bin/main/files_out.txt')
    expected = 'source-directory-data\nfile-input-data\n'

    # First fetch: not cached
    _, _, stderr = self.RunBazel(
        ['build', '//main:read_source_directory', '//main:read_files']
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(dir_out) as f:
      self.assertEqual(f.read(), expected)
    with open(files_out) as f:
      self.assertEqual(f.read(), expected)

    # After expunging: the repo is a remote cache hit and both no-cache actions
    # run locally in the same build, materializing the same files through the
    # source directory subtree walk and per-file prefetching respectively.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['build', '//main:read_source_directory', '//main:read_files']
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'sysroot/include/data.txt'))
    )
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'sysroot/include/other.txt'))
    )
    with open(dir_out) as f:
      self.assertEqual(f.read(), expected)
    with open(files_out) as f:
      self.assertEqual(f.read(), expected)

  def testUseRepoSymlinkInBuildRule_actionDoesNotUseCache(self):
    # Regression test for https://github.com/bazelbuild/bazel/issues/29656.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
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
            '  rctx.file("BUILD", "exports_files([\'link2.txt\'])")',
            '  rctx.file("data.txt", "hello")',
            # A chain of symlinks ending at a regular file. Only link2.txt is a
            # declared input of the consuming action; link1.txt and data.txt are
            # reached purely by resolving it.
            '  rctx.symlink("data.txt", "link1.txt")',
            '  rctx.symlink("link1.txt", "link2.txt")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_link",',
            '  srcs = ["@my_repo//:link2.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    link2 = os.path.join(repo_dir, 'link2.txt')
    out = self.Path('bazel-bin/main/out.txt')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.islink(link2))
    self.assertTrue(os.path.exists(link2))
    with open(out) as f:
      self.assertEqual(f.read(), 'hello')

    # After expunging: the repo is a remote cache hit and is not fully
    # materialized, but the no-cache action still runs locally and must be able
    # to read the symlink it depends on.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.islink(link2))
    self.assertTrue(os.path.exists(link2))
    self.assertTrue(os.path.exists(out))
    with open(out) as f:
      self.assertEqual(f.read(), 'hello')

  def testTopLevelSymlinkToRepoFile(self):
    # A symlink action doesn't read its input, so it creates its output before
    # the file it points to has been downloaded. On Windows, the output is a
    # copy of that file unless symlinks are enabled, which can only be made once
    # the file is available.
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
        'main/symlink.bzl',
        [
            'def _symlink_impl(ctx):',
            '  out = ctx.actions.declare_file(ctx.label.name + ".txt")',
            '  ctx.actions.symlink(output = out, target_file = ctx.file.src)',
            '  return [DefaultInfo(files = depset([out]))]',
            'symlink = rule(',
            '  implementation = _symlink_impl,',
            '  attrs = {"src": attr.label(allow_single_file = True)},',
            ')',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'load("//main:symlink.bzl", "symlink")',
            'symlink(name = "link", src = "@my_repo//:data.txt")',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    out = self.Path('bazel-bin/main/link.txt')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '//main:link'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(out) as f:
      self.assertEqual(f.read(), 'hello')

    # After expunging: cached, with data.txt only being downloaded since the
    # top-level output points to it.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:link'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    with open(out) as f:
      self.assertEqual(f.read(), 'hello')

  def testSourceDirectoryWithSymlinkToDirectory_expandedExecutionLog(self):
    # Regression test for https://github.com/bazelbuild/bazel/issues/30264:
    # the expanded execution log walks directory inputs on the overlay file
    # system and used to crash Bazel on a symlink that resolves to a directory.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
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
                '  rctx.file("BUILD", "filegroup(name=\'dir\','
                " srcs=['pkg'], visibility=['//visibility:public'])\")"
            ),
            '  rctx.file("pkg/sub/data.txt", "hello")',
            # A symlink pointing at a sibling directory.
            '  rctx.symlink("pkg/sub", "pkg/sub_link")',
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
            '  cmd = "cat $(location @my_repo//:dir)/sub/data.txt > $@",',
            ')',
        ],
    )

    # First build: the repo is fetched to disk and the action executes locally,
    # seeding the remote cache.
    _, _, stderr = self.RunBazel(['build', '//main:use_dir'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

    # After expunging, the repo is served from the in-memory overlay file
    # system and the action is a remote cache hit, so its inputs are never
    # staged locally. Logging the expanded execution log still walks the source
    # directory input on the overlay file system and encounters the symlink
    # that resolves to a directory.
    self.RunBazel(['clean', '--expunge'])
    exec_log = self.Path('exec_log.json')
    _, _, stderr = self.RunBazel([
        'build',
        '//main:use_dir',
        '--remote_download_outputs=minimal',
        '--execution_log_json_file=' + exec_log,
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    with open(exec_log) as f:
      log = f.read()
    self.assertIn('pkg/sub/data.txt', log)
    self.assertIn('main/out.txt', log)

  def testRepoSymlinkChainMaterializationIsConsistent(self):
    # Full repo materialization (triggered by another repo accessing my_repo)
    # and lazy action-input materialization (triggered by a local action
    # consuming a single symlink from my_repo) must produce the same on-disk
    # representation for the symlink chain, rather than e.g. collapsing the
    # chain to its resolved target in one case but not the other.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            (
                'other_repo_rule ='
                ' use_repo_rule("//:other_repo.bzl", "other_repo_rule")'
            ),
            'other_repo_rule(name = "other", build_file = "@my_repo//:BUILD")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "filegroup(name=\'haha\')\\n'
                "exports_files(['link2.txt'])\")"
            ),
            '  rctx.file("data.txt", "hello")',
            # A chain of symlinks ending at a regular file.
            '  rctx.symlink("data.txt", "link1.txt")',
            '  rctx.symlink("link1.txt", "link2.txt")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            # Reading my_repo's BUILD through rctx.path, unlike reading it by
            # label, forces full materialization of my_repo.
            '  rctx.file("BUILD", rctx.read(rctx.path(rctx.attr.build_file)))',
            # other is not reproducible, so it is always fetched and re-triggers
            # materialization of my_repo from the cache.
            '  return rctx.repo_metadata()',
            (
                'other_repo_rule = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_link",',
            '  srcs = ["@my_repo//:link2.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    chain = ['link2.txt', 'link1.txt', 'data.txt']

    def snapshot():
      # Record a platform-independent structural layout: whether each path is a
      # symlink/file/absent and the contents it ultimately resolves to. The raw
      # symlink target string is intentionally not compared, as its
      # representation differs across platforms.
      layout = {}
      for name in chain:
        p = os.path.join(repo_dir, name)
        kind = (
            'symlink'
            if os.path.islink(p)
            else 'file'
            if os.path.isfile(p)
            else 'absent'
        )
        content = None
        if os.path.exists(p):
          with open(p) as f:
            content = f.read()
        layout[name] = (kind, content)
      return layout

    # Cold build: my_repo is fetched and uploaded to the remote repo contents
    # cache.
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Full materialization: my_repo is restored from the cache into the overlay
    # and then fully materialized because other accesses it.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    full_layout = snapshot()
    self.assertEqual(full_layout['data.txt'], ('file', 'hello'))

    # Lazy action-input materialization: my_repo is restored from the cache into
    # the overlay and only the symlink consumed by the local action (and its
    # resolved target) is materialized.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    print('\n'.join(stderr))
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    action_layout = snapshot()

    # The symlink chain must be reproduced identically, not collapsed to its
    # resolved target: link2.txt and link1.txt must both remain symlinks (a
    # collapsed chain would drop the intermediate link1.txt) that resolve to the
    # file's contents.
    self.assertEqual(action_layout, full_layout)
    self.assertEqual(action_layout['link2.txt'], ('symlink', 'hello'))
    self.assertEqual(action_layout['link1.txt'], ('symlink', 'hello'))
    self.assertEqual(action_layout['data.txt'], ('file', 'hello'))
    if not self.IsWindows():
      # The exact relative symlink targets are reproduced (POSIX only, as the
      # representation is platform-dependent).
      self.assertEqual(
          os.readlink(os.path.join(repo_dir, 'link2.txt')), 'link1.txt'
      )
      self.assertEqual(
          os.readlink(os.path.join(repo_dir, 'link1.txt')), 'data.txt'
      )

  def doTestInputBelowSymlinkedDirectories(self, name):
    # The symlinks at the directories above an input of a local action must be
    # reproduced on disk rather than created as regular directories, which
    # would no longer match the contents of the repo and make its full
    # materialization fail.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            (
                'other_repo_rule ='
                ' use_repo_rule("//:other_repo.bzl", "other_repo_rule")'
            ),
            'other_repo_rule(name = "other", build_file = "@my_repo//:BUILD")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "exports_files('
                "['alias/inner_link/nested.txt'])\\n"
                "filegroup(name='inner_dir', srcs=['alias/inner_link'],"
                " visibility=['//visibility:public'])\")"
            ),
            '  rctx.file("real/file.txt", "file")',
            '  rctx.file("real/subdir/nested.txt", "nested")',
            # A chain of directory symlinks with another directory symlink below
            # its target.
            '  rctx.symlink("real", "alias2")',
            '  rctx.symlink("alias2", "alias")',
            '  rctx.symlink("real/subdir", "real/inner_link")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            # Reading my_repo's BUILD forces full materialization of my_repo.
            '  rctx.read(rctx.path(rctx.attr.build_file))',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  return rctx.repo_metadata()',
            (
                'other_repo_rule = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_file",',
            '  srcs = ["@my_repo//:alias/inner_link/nested.txt"],',
            '  outs = ["use_file.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
            'genrule(',
            '  name = "use_source_directory",',
            '  srcs = ["@my_repo//:inner_dir"],',
            '  outs = ["use_source_directory.txt"],',
            '  cmd = "cat $</nested.txt > $@",',
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    target = '//main:' + name
    out = self.Path('bazel-bin/main/%s.txt' % name)

    def assert_symlinks_reproduced():
      for link, link_target, resolved in [
          ('alias', 'alias2', 'real'),
          ('alias2', 'real', 'real'),
          ('real/inner_link', '../real/subdir', 'real/subdir'),
      ]:
        self.assertTrue(
            os.path.samefile(
                os.path.join(repo_dir, link), os.path.join(repo_dir, resolved)
            ),
            link,
        )
        if not self.IsWindows():
          # The exact relative symlink targets are reproduced (POSIX only, as
          # the representation is platform-dependent).
          self.assertEqual(
              os.readlink(os.path.join(repo_dir, link)), link_target
          )

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', target])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: the repo is a remote cache hit and is not fully
    # materialized, but the no-cache action still runs locally and must be able
    # to read its input through the symlinks.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', target])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'real/file.txt')))
    assert_symlinks_reproduced()
    with open(out) as f:
      self.assertEqual(f.read(), 'nested')

    # Fetch other: my_repo is fully materialized, which plants the symlinks
    # again.
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    assert_symlinks_reproduced()
    with open(os.path.join(repo_dir, 'alias/file.txt')) as f:
      self.assertEqual(f.read(), 'file')

  def testUseRepoFileBelowSymlinkedDirectories_actionDoesNotUseCache(self):
    self.doTestInputBelowSymlinkedDirectories('use_file')

  def testUseSourceDirectoryBelowSymlinkedDirectories_actionDoesNotUseCache(
      self,
  ):
    self.doTestInputBelowSymlinkedDirectories('use_source_directory')

  def testMaterializationReproducesSymlinkLoops(self):
    # Symlinks that form a loop are reproduced verbatim when the repo is
    # materialized, just like dangling symlinks.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            (
                'other_repo_rule ='
                ' use_repo_rule("//:other_repo.bzl", "other_repo_rule")'
            ),
            'other_repo_rule(name = "other", build_file = "@my_repo//:BUILD")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.file("real/file.txt", "file")',
            '  rctx.symlink("loop_b", "loop_a")',
            '  rctx.symlink("loop_a", "loop_b")',
            '  rctx.symlink("loop/subdir", "loop")',
            '  rctx.symlink("self", "self")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            # Resolving my_repo's BUILD to a path forces full materialization of
            # my_repo.
            '  rctx.read(rctx.path(rctx.attr.build_file))',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  return rctx.repo_metadata()',
            (
                'other_repo_rule = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label()})'
            ),
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: my_repo is a remote cache hit and fully materialized
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    with open(os.path.join(repo_dir, 'real/file.txt')) as f:
      self.assertEqual(f.read(), 'file')
    for link, link_target in [
        ('loop_a', 'loop_b'),
        ('loop_b', 'loop_a'),
        ('loop', 'loop/subdir'),
        ('self', 'self'),
    ]:
      self.assertTrue(os.path.islink(os.path.join(repo_dir, link)), link)
      if not self.IsWindows():
        self.assertEqual(os.readlink(os.path.join(repo_dir, link)), link_target)

  def testRepoWithSymlinkChainIntoMainRepoIsNotCached(self):
    # A repo containing a symlink chain that ends with a symlink pointing at a
    # file in the main repo must not be added to the remote repo contents
    # cache: when restored from the cache, the chain would only exist in the
    # in-memory overlay file system, which can't resolve symlinks that cross
    # over into the native file system.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo", main_file = "//:main_data.txt")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile('main_data.txt', ['main_hello'])
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'link2.txt\'])")',
            # A chain of symlinks whose last link points (via an absolute path)
            # at a source file in the main repo.
            '  rctx.symlink(rctx.attr.main_file, "main_link.txt")',
            '  rctx.symlink("main_link.txt", "link1.txt")',
            '  rctx.symlink("link1.txt", "link2.txt")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            (
                'repo = repository_rule(_repo_impl,'
                ' attrs={"main_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_link",',
            '  srcs = ["@my_repo//:link2.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    out = self.Path('bazel-bin/main/out.txt')

    def assert_chain_on_disk():
      for name in ['link2.txt', 'link1.txt', 'main_link.txt']:
        self.assertTrue(os.path.islink(os.path.join(repo_dir, name)))
        with open(os.path.join(repo_dir, name)) as f:
          self.assertEqual(f.read(), 'main_hello\n')
      if not self.IsWindows():
        # The exact symlink targets are preserved (POSIX only, as the
        # representation is platform-dependent). The absolute symlink into the
        # main repo is not replanted to a relative path.
        self.assertEqual(
            os.readlink(os.path.join(repo_dir, 'link2.txt')), 'link1.txt'
        )
        self.assertEqual(
            os.readlink(os.path.join(repo_dir, 'link1.txt')), 'main_link.txt'
        )
        self.assertTrue(
            os.path.isabs(os.readlink(os.path.join(repo_dir, 'main_link.txt')))
        )

    # Cold build: my_repo is fetched, but not uploaded to the remote repo
    # contents cache due to the symlink pointing into the main repo.
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    assert_chain_on_disk()
    with open(out) as f:
      self.assertEqual(f.read(), 'main_hello\n')

    # After expunging, the repo is fetched again rather than restored from the
    # cache and the symlink chain keeps working.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    assert_chain_on_disk()
    with open(out) as f:
      self.assertEqual(f.read(), 'main_hello\n')

  def testRepoExternalSymlinkMaterializationIsConsistent(self):
    # A repo source symlink whose target lives in *another* repo (an absolute
    # symlink into that repo) must be reproduced identically by full repo
    # materialization and by lazy action-input materialization.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'dep_repo_rule = use_repo_rule("//:dep_repo.bzl", "dep_repo_rule")',
            'dep_repo_rule(name = "dep_repo")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            (
                'repo(name = "my_repo", external_file ='
                ' "@dep_repo//:dep_data.txt")'
            ),
            (
                'other_repo_rule ='
                ' use_repo_rule("//:other_repo.bzl", "other_repo_rule")'
            ),
            (
                'other_repo_rule(name = "other", build_file ='
                ' "@my_repo//:BUILD", dep_file = "@dep_repo//:dep_data.txt")'
            ),
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'dep_repo.bzl',
        [
            'def _dep_repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'dep_data.txt\'])")',
            '  rctx.file("dep_data.txt", "dep_hello")',
            '  return rctx.repo_metadata(reproducible=True)',
            'dep_repo_rule = repository_rule(_dep_repo_impl)',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "filegroup(name=\'haha\')\\n'
                "exports_files(['external_link.txt'])\")"
            ),
            # An absolute symlink pointing at a file in another repo.
            '  rctx.symlink(rctx.attr.external_file, "external_link.txt")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            (
                'repo = repository_rule(_repo_impl,'
                ' attrs={"external_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            # Materialize dep_repo before my_repo so that the external symlink
            # target exists when my_repo is materialized.
            '  rctx.watch(rctx.attr.dep_file)',
            '  rctx.file("BUILD", rctx.read(rctx.path(rctx.attr.build_file)))',
            '  return rctx.repo_metadata()',
            (
                'other_repo_rule = repository_rule(_other_repo_impl,'
                ' attrs={"build_file": attr.label(), "dep_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "use_link",',
            '  srcs = ["@my_repo//:external_link.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    repo_dir = self.RepoDir('my_repo')
    external_link = os.path.join(repo_dir, 'external_link.txt')

    def snapshot():
      # The raw (absolute) symlink target string is intentionally not compared,
      # as its representation differs across platforms; comparing whether it is
      # a symlink and what it resolves to is sufficient and portable.
      layout = {}
      layout['type'] = (
          'symlink'
          if os.path.islink(external_link)
          else 'file'
          if os.path.isfile(external_link)
          else 'absent'
      )
      # The resolved content (follows the cross-repo symlink on disk).
      layout['resolves_to'] = (
          open(external_link).read() if os.path.exists(external_link) else None
      )
      return layout

    # Cold build: my_repo and dep_repo are fetched and uploaded to the cache.
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Full materialization: my_repo is restored from the cache into the overlay
    # and fully materialized (along with dep_repo) because other accesses it.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    else:
      self.assertIn('JUST FETCHED', '\n'.join(stderr))
    full_layout = snapshot()

    # Lazy action-input materialization: only external_link.txt and its resolved
    # target in dep_repo are materialized.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_link'])
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    else:
      self.assertIn('JUST FETCHED', '\n'.join(stderr))
    action_layout = snapshot()

    # The cross-repo symlink must be reproduced (as an absolute symlink into the
    # other repo) and resolve to the other repo's file contents in both cases.
    self.assertEqual(action_layout, full_layout)
    self.assertEqual(action_layout['type'], 'symlink')
    self.assertEqual(action_layout['resolves_to'], 'dep_hello')

  def setUpExternalSymlinkWithNativeTargetRepo(self):
    """Creates a repo with a symlink pointing to another, remotely cached repo.

    The target repo is materialized on disk, while the repo containing the
    symlink is restored into the in-memory overlay if
    CROSS_REPO_SYMLINKS_CACHEABLE, and refetched otherwise.

    Returns:
      A tuple of the path of the repo containing the symlink, the path of the
      repo containing its target, and the path of the symlink.
    """
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'dep_repo_rule = use_repo_rule("//:dep_repo.bzl", "dep_repo_rule")',
            'dep_repo_rule(name = "dep_repo")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            (
                'repo(name = "my_repo", external_file ='
                ' "@dep_repo//:dep_data.txt")'
            ),
            (
                'materializer_rule ='
                ' use_repo_rule("//:materializer.bzl", "materializer_rule")'
            ),
            (
                'materializer_rule(name = "materializer", dep_file ='
                ' "@dep_repo//:dep_data.txt")'
            ),
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'dep_repo.bzl',
        [
            'def _dep_repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'dep_data.txt\'])")',
            '  rctx.file("dep_data.txt", "dep_hello")',
            '  print("JUST FETCHED DEP_REPO")',
            '  return rctx.repo_metadata(reproducible=True)',
            'dep_repo_rule = repository_rule(_dep_repo_impl)',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            (
                '  rctx.file("BUILD", "filegroup(name=\'haha\')\\n'
                "exports_files(['external_link.txt'])\")"
            ),
            '  rctx.symlink(rctx.attr.external_file, "external_link.txt")',
            '  print("JUST FETCHED MY_REPO")',
            '  return rctx.repo_metadata(reproducible=True)',
            (
                'repo = repository_rule(_repo_impl,'
                ' attrs={"external_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'materializer.bzl',
        [
            'def _materializer_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.read(rctx.path(rctx.attr.dep_file))',
            '  return rctx.repo_metadata()',
            (
                'materializer_rule = repository_rule(_materializer_impl,'
                ' attrs={"dep_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'genrule(',
            '  name = "remote",',
            '  srcs = ["@my_repo//:external_link.txt"],',
            '  outs = ["remote.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
            'genrule(',
            '  name = "local",',
            '  srcs = ["@my_repo//:external_link.txt"],',
            '  outs = ["local.txt"],',
            '  cmd = "cat $< > $@",',
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    # Populate the remote repo contents cache without creating an action-cache
    # entry for either genrule.
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr_text = '\n'.join(stderr)
    self.assertIn('JUST FETCHED DEP_REPO', stderr_text)
    self.assertIn('JUST FETCHED MY_REPO', stderr_text)

    my_repo_dir = self.RepoDir('my_repo')
    dep_repo_dir = self.RepoDir('dep_repo')
    external_link = os.path.join(my_repo_dir, 'external_link.txt')

    # Materialize only dep_repo in a fresh output base.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@materializer//:haha'])
    self.assertNotIn('JUST FETCHED DEP_REPO', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(dep_repo_dir, 'dep_data.txt')))
    self.assertFalse(os.path.lexists(external_link))

    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      # Restore my_repo into the in-memory overlay while leaving dep_repo on
      # the native file system.
      self.assertNotIn('JUST FETCHED MY_REPO', '\n'.join(stderr))
      self.assertFalse(os.path.exists(os.path.join(my_repo_dir, 'BUILD')))
      self.assertFalse(os.path.lexists(external_link))
    else:
      # my_repo is refetched rather than restored from the cache as its symlink
      # points out of the repo.
      self.assertIn('JUST FETCHED MY_REPO', '\n'.join(stderr))
      self.assertTrue(os.path.exists(os.path.join(my_repo_dir, 'BUILD')))
      self.assertTrue(os.path.islink(external_link))

    return my_repo_dir, dep_repo_dir, external_link

  def testRepoExternalSymlinkWithNativeTargetRepo(self):
    my_repo_dir, _, external_link = (
        self.setUpExternalSymlinkWithNativeTargetRepo()
    )

    # A remote action must be able to consume the symlink as an action input
    # without materializing or refetching its repo.
    _, _, stderr = self.RunBazel([
        'build',
        '//main:remote',
        '--spawn_strategy=remote',
        '--remote_executor=grpc://localhost:' + str(self._worker_port),
    ])
    self.assertNotIn('JUST FETCHED MY_REPO', '\n'.join(stderr))
    with open(self.Path('bazel-bin/main/remote.txt')) as f:
      self.assertEqual(f.read(), 'dep_hello')
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      self.assertFalse(os.path.exists(os.path.join(my_repo_dir, 'BUILD')))
      self.assertFalse(os.path.lexists(external_link))

  def testRepoExternalSymlinkWithNativeTargetRepoUpload(self):
    my_repo_dir, _, external_link = (
        self.setUpExternalSymlinkWithNativeTargetRepo()
    )

    # Remove the target contents from the CAS so remote input upload has to
    # read through the symlink instead of reusing the repository blob.
    dep_blob = self.DeleteCasEntry(b'dep_hello')

    # A remote action must be able to upload the native target through the
    # symlink path.
    _, _, stderr = self.RunBazel([
        'build',
        '//main:remote',
        '--spawn_strategy=remote',
        '--remote_executor=grpc://localhost:' + str(self._worker_port),
    ])
    self.assertNotIn('JUST FETCHED MY_REPO', '\n'.join(stderr))
    self.assertTrue(os.path.exists(dep_blob))
    with open(self.Path('bazel-bin/main/remote.txt')) as f:
      self.assertEqual(f.read(), 'dep_hello')
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      self.assertFalse(os.path.exists(os.path.join(my_repo_dir, 'BUILD')))
      self.assertFalse(os.path.lexists(external_link))

  def testRepoExternalSymlinkWithNativeTargetRepoLocalAction(self):
    my_repo_dir, _, external_link = (
        self.setUpExternalSymlinkWithNativeTargetRepo()
    )

    # A local action needs the symlink on the host file system.
    self.RunBazel([
        'build',
        '//main:local',
        '--spawn_strategy=local',
    ])
    with open(self.Path('bazel-bin/main/local.txt')) as f:
      self.assertEqual(f.read(), 'dep_hello')
    self.assertTrue(os.path.islink(external_link))
    with open(external_link) as f:
      self.assertEqual(f.read(), 'dep_hello')
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      self.assertFalse(os.path.exists(os.path.join(my_repo_dir, 'BUILD')))

  def testLostRemoteFile_build(self):
    # Create a repo with two BUILD files (one in a subpackage), build a target
    # from one to cause it to be cached, then build that target again after
    # expunging to verify it is cached.
    # Then, restart the worker and build a target in the other build file.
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

    repo_dir = self.RepoDir('my_repo')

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
    # The restart recovers @my_repo. A second one for @platforms isn't needed
    # since Bazel's own lockfile write no longer invalidates the repos that
    # were already evaluated.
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

  def testMemoryPressureRestartDuringCachedFetch(self):
    # Regression test for a cached repo fetch that is interrupted by memory
    # pressure (Skyframe drops the fetch's WorkerSkyKeyComputeState, which
    # cancels the worker thread) and restarted within the same command. The
    # restarted fetch must not lose the native copies of prefetched files
    # (REPO.bazel and .bzl files) downloaded by the interrupted attempt.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'churn = use_repo_rule("//:churn.bzl", "churn")',
            'churn(name = "churn_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    # The many sizable .bzl files make the prefetching phase of the cached
    # fetch long enough that a memory-pressure state drop reliably lands while
    # some prefetched files have been downloaded and others haven't.
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("REPO.bazel", "# repo boundary\\n")',
            '  rctx.file("defs.bzl", "x = 1\\n")',
            '  for i in range(400):',
            (
                '  '
                '  rctx.file("bulk_%d.bzl" % i,'
                ' "s = \'%d %s\'\\n" % (i, "a" * 1000000))'
            ),
            (
                '  rctx.file("BUILD",'
                " \"load(':defs.bzl', 'x')\\nfilegroup(name='target')\")"
            ),
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    # An uncacheable repo whose fetch allocates lots of garbage to trigger
    # minor GC events. Together with --skyframe_high_water_mark_threshold=0,
    # each such event drops all SkyKeyComputeStates, cancelling and restarting
    # the concurrent cached fetch of my_repo.
    self.ScratchFile(
        'churn.bzl',
        [
            'def _churn_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'churn\')")',
            '  total = 0',
            '  for i in range(300):',
            '    total += len([str(j) for j in range(200000)])',
            '  print("CHURNED %d" % total)',
            'churn = repository_rule(_churn_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # Populate the remote repo contents cache and verify that the repo is
    # served from it afterwards. addToCache uploads the repo contents
    # synchronously as part of the fetch, so a single build suffices.
    _, _, stderr = self.RunBazel(['build', '@my_repo//:target'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:target'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Fetch from the cache while the concurrent fetch of churn_repo triggers
    # memory-pressure state drops. The drop budget is bounded: with an
    # unlimited budget, every fetch attempt of churn_repo would be cancelled
    # by the GC events it itself causes and the build would never finish, and
    # a fetch attempt whose remote cache lookup is cancelled mid-flight may
    # legitimately fall back to a full fetch. Since the timing of GC events is
    # inherently nondeterministic, retry a few times until a run in which the
    # cached fetch of my_repo was interrupted and still served from the cache.
    # A restart is only reported as a transient fetch progress update, which
    # the UI renders into the progress bar. The bar only lists ongoing fetches
    # in its long form, which requires cursor control, and only emits every
    # update without a rate limit. A wide terminal keeps the message on a
    # single line and thus greppable.
    restart_message = (
        'Fetching repository @@%s; fetch interrupted due to memory pressure'
        % os.path.basename(repo_dir)
    )

    def assert_repo_file(name, expected):
      path = os.path.join(repo_dir, name)
      self.assertTrue(os.path.exists(path), '%s is missing' % name)
      with open(path, 'r') as f:
        actual = f.read()
      if actual != expected:
        # Don't include the full contents in the message, they can be large.
        self.fail(
            '%s is corrupt: expected %d bytes, got %d bytes starting with %r'
            % (name, len(expected), len(actual), actual[:100])
        )

    for attempt in range(5):
      self.RunBazel(['clean', '--expunge'])
      # The drop budget is shared by all fetches in the build below and is used
      # up by whichever of them allocates first, so an unrelated repo can
      # exhaust it before my_repo is even fetched. On Windows, test_base
      # registers a Python toolchain from rules_python, whose fetch reliably
      # does so. Fetching it without a remote cache materializes it on disk, so
      # that the build below finds it up to date instead of having to inject it
      # from the remote repo contents cache into the memory of its own server.
      self.RunBazel(['fetch', '--repo=@@rules_python+', '--remote_cache='])
      exit_code, _, stderr = self.RunBazel(
          [
              # A small heap makes minor GC events frequent under allocation
              # pressure.
              '--host_jvm_args=-Xmx512m',
              'build',
              '--skyframe_high_water_mark_threshold=0',
              '--skyframe_high_water_mark_minor_gc_drops_per_invocation=8',
              '--skyframe_high_water_mark_full_gc_drops_per_invocation=8',
              '--curses=yes',
              '--color=no',
              '--show_progress_rate_limit=0',
              '--terminal_columns=500',
              '@my_repo//:target',
              '@churn_repo//:churn',
          ],
          allow_failure=True,
      )
      stderr = '\n'.join(stderr)
      # An interrupted fetch must never corrupt the repo, in particular not
      # lose or truncate the native copies of prefetched files.
      self.assertEqual(exit_code, 0, stderr)
      assert_repo_file('REPO.bazel', '# repo boundary\n')
      assert_repo_file('defs.bzl', 'x = 1\n')
      for i in (0, 399):
        assert_repo_file(
            'bulk_%d.bzl' % i, "s = '%d %s'\n" % (i, 'a' * 1000000)
        )
      interrupted = restart_message in stderr
      refetched = 'JUST FETCHED' in stderr
      print(
          'poison attempt %d: interrupted=%s refetched=%s'
          % (attempt, interrupted, refetched)
      )
      if interrupted and not refetched:
        break
    else:
      self.fail(
          'the cached fetch of my_repo was never both interrupted by a'
          ' memory-pressure compute state drop and served from the cache'
      )

  def doTestMaterializationWithInternalAndExternalSymlinks(
      self, *, expect_symlinks, watch_dep_file=True
  ):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'dep_repo_rule = use_repo_rule("//:dep_repo.bzl", "dep_repo_rule")',
            'dep_repo_rule(name = "dep_repo")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            (
                'repo(name = "my_repo",'
                ' external_file = "@dep_repo//:dep_data.txt")'
            ),
            (
                'other_repo_rule ='
                ' use_repo_rule("//:other_repo.bzl", "other_repo_rule")'
            ),
            (
                'other_repo_rule(name = "other",'
                ' build_file = "@my_repo//:BUILD",'
                ' dep_file = "@dep_repo//:dep_data.txt")'
            ),
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'dep_repo.bzl',
        [
            'def _dep_repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'dep_data.txt\'])")',
            '  rctx.file("dep_data.txt", "dep_hello")',
            '  print("JUST FETCHED DEP_REPO")',
            '  return rctx.repo_metadata(reproducible=True)',
            'dep_repo_rule = repository_rule(_dep_repo_impl)',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.file("data.txt", "hello")',
            '  rctx.symlink("data.txt", "internal_link.txt")',
            '  rctx.symlink(rctx.attr.external_file, "external_link.txt")',
            '  print("JUST FETCHED MY_REPO")',
            '  return rctx.repo_metadata(reproducible=True)',
            (
                'repo = repository_rule(_repo_impl,'
                ' attrs={"external_file": attr.label()})'
            ),
        ],
    )
    other_repo_lines = [
        'def _other_repo_impl(rctx):',
    ]
    if watch_dep_file:
      # Materialize dep_repo before my_repo so that the external
      # symlink target exists when my_repo is materialized.
      other_repo_lines.append('  rctx.watch(rctx.attr.dep_file)')
    other_repo_lines.extend([
        '  rctx.file("BUILD", rctx.read(rctx.path(rctx.attr.build_file)))',
        # other_repo is not reproducible, so it is always fetched
        # and triggers materialization of my_repo.
        '  return rctx.repo_metadata()',
        (
            'other_repo_rule = repository_rule(_other_repo_impl,'
            ' attrs={"build_file": attr.label(),'
            ' "dep_file": attr.label()})'
        ),
    ])
    self.ScratchFile('other_repo.bzl', other_repo_lines)

    repo_dir = self.RepoDir('my_repo')
    internal_link = os.path.join(repo_dir, 'internal_link.txt')
    external_link = os.path.join(repo_dir, 'external_link.txt')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    stderr_text = '\n'.join(stderr)
    self.assertIn('JUST FETCHED MY_REPO', stderr_text)
    self.assertIn('JUST FETCHED DEP_REPO', stderr_text)
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    if expect_symlinks:
      self.assertTrue(os.path.islink(internal_link))
      self.assertTrue(os.path.islink(external_link))
    with open(internal_link) as f:
      self.assertEqual(f.read(), 'hello')
    with open(external_link) as f:
      self.assertEqual(f.read(), 'dep_hello')

    # After expunging: my_repo cached, not materialized
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    if CROSS_REPO_SYMLINKS_CACHEABLE or not expect_symlinks:
      # Without symlink support, rctx.symlink falls back to copying the target
      # file, so the repo doesn't contain any symlinks pointing out of it and
      # is cached even when repos with cross-repo symlinks aren't.
      self.assertNotIn('JUST FETCHED MY_REPO', '\n'.join(stderr))
      self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    else:
      # my_repo is refetched, which also materializes dep_repo as its file is
      # referenced by label.
      self.assertIn('JUST FETCHED MY_REPO', '\n'.join(stderr))
      self.assertNotIn('JUST FETCHED DEP_REPO', '\n'.join(stderr))
      self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))

    # Fetch other: my_repo materialized; dep_repo only if watch_dep_file.
    _, _, stderr = self.RunBazel(['build', '@other//:haha'])
    stderr_text = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED MY_REPO', stderr_text)
    self.assertNotIn('JUST FETCHED DEP_REPO', stderr_text)
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'data.txt')))
    if expect_symlinks:
      self.assertTrue(os.path.islink(internal_link))
      self.assertTrue(os.path.islink(external_link))
    with open(internal_link) as f:
      self.assertEqual(f.read(), 'hello')
    if watch_dep_file or not CROSS_REPO_SYMLINKS_CACHEABLE:
      with open(external_link) as f:
        self.assertEqual(f.read(), 'dep_hello')
    else:
      # dep_repo was not materialized, so the external symlink is dangling.
      self.assertFalse(os.path.exists(external_link))

  def testMaterializationWithInternalAndExternalSymlinks(self):
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          [
              'startup --windows_enable_symlinks',
          ],
          mode='a',
      )
    self.doTestMaterializationWithInternalAndExternalSymlinks(
        expect_symlinks=True
    )

  def testMaterializationWithInternalAndExternalSymlinks_withoutSymlinksOnWindows(
      self,
  ):
    if not self.IsWindows():
      self.skipTest('This test is only relevant on Windows')
    self.doTestMaterializationWithInternalAndExternalSymlinks(
        expect_symlinks=False
    )

  def testMaterializationWithDanglingExternalSymlink(self):
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          [
              'startup --windows_enable_symlinks',
          ],
          mode='a',
      )
    self.doTestMaterializationWithInternalAndExternalSymlinks(
        expect_symlinks=True, watch_dep_file=False
    )

  def testBzlFilePrefetching(self):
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
            '  rctx.file("BUILD", """',
            'load(":nested.bzl", "nested_fg")',
            'nested_fg(name = "haha")',
            '""")',
            '  rctx.file("nested.bzl", """',
            'load("//subdir:more_nested.bzl", "more_nested_fg")',
            'def nested_fg(name):',
            '  more_nested_fg(name = name)',
            '""")',
            '  rctx.file("subdir/BUILD")',
            '  rctx.file("subdir/more_nested.bzl", """',
            'def more_nested_fg(name):',
            '  native.filegroup(name = name)',
            '""")',
            '  rctx.file("file.txt", "hello")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'file.txt')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'subdir/BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'nested.bzl')))
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'subdir/more_nested.bzl'))
    )

    # After expunging: cached, .bzl files materialized
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'file.txt')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'subdir/BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'nested.bzl')))
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'subdir/more_nested.bzl'))
    )

    # After expunging, without using repo contents cache: not cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel([
        '--noexperimental_remote_repo_contents_cache',
        'build',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'file.txt')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'subdir/BUILD')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'nested.bzl')))
    self.assertTrue(
        os.path.exists(os.path.join(repo_dir, 'subdir/more_nested.bzl'))
    )

  def testBzlSymlinkLoadedByBuildFile(self):
    # Regression test for
    # https://github.com/bazelbuild/bazel/issues/29656#issuecomment-4808145049.
    #
    # A repo's BUILD file loads a .bzl file that is a symlink. On a remote repo
    # contents cache hit, the repo is injected into the overlay file system but
    # not materialized on disk. Reads of .bzl (and REPO.bazel) files are
    # redirected to the native file system on the assumption that they were
    # prefetched during injection, but symlinks are never prefetched
    # themselves, only the regular file they resolve to.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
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
            '  rctx.file("BUILD", """',
            'load(":helper.bzl", "the_name")',
            'filegroup(name = the_name)',
            '""")',
            '  rctx.file("real_helper.bzl", \'the_name = "haha"\')',
            '  rctx.symlink("real_helper.bzl", "helper.bzl")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.islink(os.path.join(repo_dir, 'helper.bzl')))

    # After expunging: cached. The repo is injected but not materialized; the
    # symlinked .bzl file loaded by the BUILD file must still be readable.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'helper.bzl')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'real_helper.bzl')))

  def testBzlSymlinkToNonBzlFileLoadedByBuildFile(self):
    # Like testBzlSymlinkLoadedByBuildFile, but the symlink target's own name
    # does not mark it for prefetching. Whether a read is served from the
    # native file system is decided by the path it is made through, so the
    # target has to be prefetched anyway.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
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
            '  rctx.file("BUILD", """',
            'load(":helper.bzl", "the_name")',
            'filegroup(name = the_name)',
            '""")',
            '  rctx.file("real_helper.txt", \'the_name = "haha"\')',
            '  rctx.symlink("real_helper.txt", "helper.bzl")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.islink(os.path.join(repo_dir, 'helper.bzl')))

    # After expunging: cached. The repo is injected but not materialized; the
    # symlink target must have been prefetched even though it isn't named like
    # a file that is loaded.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'helper.bzl')))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'real_helper.txt')))

  def testBzlSymlinkToOtherRepoLoadedByBuildFile(self):
    # Regression test for
    # https://github.com/bazelbuild/bazel/issues/29656#issuecomment-4808145049.
    #
    # Cross-repo variant of testBzlSymlinkLoadedByBuildFile.
    if self.IsWindows():
      self.ScratchFile(
          '.bazelrc',
          ['startup --windows_enable_symlinks'],
          mode='a',
      )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'helper_repo = use_repo_rule("//:helper_repo.bzl", "helper_repo")',
            'helper_repo(name = "helper_repo")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'helper_repo.bzl',
        [
            'def _helper_repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'helper.bzl\'])")',
            '  rctx.file("helper.bzl", \'the_name = "haha"\')',
            '  print("JUST FETCHED HELPER")',
            '  return rctx.repo_metadata(reproducible=True)',
            'helper_repo = repository_rule(_helper_repo_impl)',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", """',
            'load(":helper.bzl", "the_name")',
            'filegroup(name = the_name)',
            '""")',
            '  rctx.symlink(Label("@helper_repo//:helper.bzl"), "helper.bzl")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    repo_dir = self.RepoDir('my_repo')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertTrue(os.path.islink(os.path.join(repo_dir, 'helper.bzl')))

    # After expunging: cached. my_repo is injected but not materialized; the
    # cross-repo symlinked .bzl loaded by the BUILD file must still be readable.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    if CROSS_REPO_SYMLINKS_CACHEABLE:
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
      self.assertFalse(os.path.exists(os.path.join(repo_dir, 'helper.bzl')))
    else:
      # my_repo is refetched, which also materializes helper_repo as its file
      # is referenced by label.
      self.assertIn('JUST FETCHED', '\n'.join(stderr))
      self.assertNotIn('JUST FETCHED HELPER', '\n'.join(stderr))
      self.assertTrue(os.path.islink(os.path.join(repo_dir, 'helper.bzl')))

  def testRun(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'bazel_dep(name = "buildozer", version = "8.5.1")',
        ],
    )

    # First fetch: not cached
    _, stdout, _ = self.RunBazel(['run', '@buildozer', '--', '--version'])
    self.assertIn('buildozer version: 8.5.1', '\n'.join(stdout))

    # After expunging: cached
    self.RunBazel(['clean', '--expunge'])
    _, stdout, _ = self.RunBazel(['run', '@buildozer', '--', '--version'])
    self.assertIn('buildozer version: 8.5.1', '\n'.join(stdout))
    repo_dir = self.RepoDir('buildozer')
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'MODULE.bazel')))

  def testRunWithSourceDirectoryInRunfiles(self):
    if self.IsWindows():
      self.skipTest('requires a shell script')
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
            '  rctx.file("dir/data.txt", "hello from a source directory")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'main/launcher.bzl',
        [
            'def _launcher_impl(ctx):',
            '  exe = ctx.actions.declare_file(ctx.label.name + ".sh")',
            '  ctx.actions.write(',
            '    exe,',
            '    "#!/bin/sh\\ncat \\"$0.runfiles/data/data.txt\\"\\n",',
            '    is_executable = True,',
            '  )',
            '  return [DefaultInfo(',
            '    executable = exe,',
            (
                '    runfiles = ctx.runfiles(root_symlinks = {"data":'
                ' ctx.file.src}),'
            ),
            '  )]',
            'launcher = rule(',
            '  implementation = _launcher_impl,',
            '  attrs = {"src": attr.label(allow_single_file = True)},',
            '  executable = True,',
            ')',
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'load("//main:launcher.bzl", "launcher")',
            'launcher(name = "launcher", src = "@my_repo//:dir")',
        ],
    )

    # First fetch: not cached
    _, stdout, stderr = self.RunBazel(['run', '//main:launcher'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertIn('hello from a source directory', '\n'.join(stdout))

    # After expunging: cached. Building the binary without downloading its
    # outputs doesn't download the contents of the source directory.
    repo_dir = self.RepoDir('my_repo')
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['build', '--remote_download_minimal', '//main:launcher']
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'dir/data.txt')))

    # Running the binary downloads them since it has the source directory in
    # its runfiles.
    _, stdout, stderr = self.RunBazel(['run', '//main:launcher'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertIn('hello from a source directory', '\n'.join(stdout))
    self.assertTrue(os.path.exists(os.path.join(repo_dir, 'dir/data.txt')))

  def testReverseDependencyDirection(self):
    # Set up two repos that retain their predeclared input hashes across two
    # builds but still reverse their dependency direction. Depending on how repo
    # cache candidates are checked, this could lead to a Skyframe cycle.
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
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED: bar', stderr)
    self.assertIn('JUST FETCHED: foo', stderr)

    # After expunging and reversing the dependency direction: not cached
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('foo_deps.txt', [''])
    self.ScratchFile('bar_deps.txt', ['@foo//:output.txt'])
    _, _, stderr = self.RunBazel(['build', '@foo//:output.txt'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED: foo', stderr)
    self.assertNotIn('JUST FETCHED: bar', stderr)

    # After expunging and reversing the dependency direction: both cached
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('foo_deps.txt', ['@bar//:output.txt'])
    self.ScratchFile('bar_deps.txt', [''])
    _, _, stderr = self.RunBazel(['build', '@foo//:output.txt'])
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)

  def testMaterializedRepoIsNotRefetchedWhenEvictedFromCache(self):
    # A repo restored from the remote repo contents cache is injected into an
    # in-memory overlay file system. When a file is later materialized on disk,
    # a contents proxy is recorded on its injected metadata. The proxy lets the
    # next build recognize the materialized file (which has no fast digest on
    # the local file system) as unchanged; without it, the file is compared by
    # contents proxy rather than digest, is considered modified, and the repo
    # is spuriously invalidated. To make such an invalidation observable,
    # the remote cache is evicted first, so a refetch can no longer be served
    # silently from the cache and must visibly re-run the repo rule.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other", data_file = "@my_repo//:data.txt")',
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
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            # Reading my_repo's data.txt forces full materialization of
            # my_repo, recording a contents proxy on each materialized file.
            # other is not reproducible, so it is always refetched
            # and re-triggers materialization.
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            (
                '  rctx.file("data_copy.txt",'
                ' rctx.read(rctx.path(rctx.attr.data_file)))'
            ),
            '  return rctx.repo_metadata()',
            (
                'other_repo = repository_rule(_other_repo_impl,'
                ' attrs={"data_file": attr.label()})'
            ),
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
            '  tags = ["no-cache"],',
            ')',
        ],
    )

    # Cold build: fetch my_repo and upload it to the remote repo contents cache.
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Restore my_repo from the cache into the overlay; the genrule reads
    # data.txt while it is still
    # overlay-resident, so its metadata is the injected remote metadata.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Fully materialize my_repo onto the local disk (other reads its files),
    # which records a contents
    # proxy on the injected metadata and evicts the repo from the overlay.
    self.RunBazel(['build', '@other//:haha'])

    # Evict everything from the remote cache. After this, my_repo can no longer
    # be silently restored
    # from the cache: any refetch must visibly re-run its repo rule.
    self.ClearRemoteCache()

    # Incremental build: the materialized repo file is recognized as unchanged
    # via its contents proxy, so my_repo is neither invalidated nor refetched.
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testChangePruningAfterFreshFetchAndCachedRestore(self):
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
            '  version = rctx.read(Label("@//:version")).strip()',
            '  rctx.file("BUILD", "")',
            '  rctx.file("stable.bzl", "NAME = \'stable\'")',
            '  rctx.file("changing.bzl", "NAME = " + repr(version))',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    for package in ('stable', 'changing'):
      self.ScratchFile(
          f'{package}/BUILD.bazel',
          [
              f'load("@my_repo//:{package}.bzl", "NAME")',
              'filegroup(name = NAME)',
          ],
      )

    def build(version):
      _, _, stderr = self.RunBazel(
          ['build', '--nobuild', '//stable:stable', f'//changing:{version}']
      )
      return '\n'.join(stderr)

    self.ScratchFile('version', ['one'])
    self.assertIn('JUST FETCHED', build('one'))
    # Let the MODULE.bazel.lock update settle before measuring package loads.
    build('one')

    # Only //changing should reload when the repository rule runs again.
    self.ScratchFile('version', ['two'])
    stderr = build('two')
    self.assertIn('JUST FETCHED', stderr)
    analyzed = 'Analyzed 2 targets (1 packages loaded, 1 target configured).'
    self.assertIn(analyzed, stderr)

    # Restoring the first version from the cache should also preserve //stable.
    self.ScratchFile('version', ['one'])
    stderr = build('one')
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertIn(analyzed, stderr)

  def testMaterializedFileIsNotTreatedAsDirtied(self):
    # Regression test for https://github.com/bazelbuild/bazel/issues/31006.
    # Materializing a repo restored from the remote repo contents cache makes
    # Bazel serve its files from disk instead of from memory, but this
    # difference in representation should not result in Skyframe invalidation.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'other_repo = use_repo_rule("//:other_repo.bzl", "other_repo")',
            'other_repo(name = "other", data_file = "@my_repo//:data.txt")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("defs.bzl", "DATA = \'data\'")',
            '  rctx.file("data.txt", "hello")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'other_repo.bzl',
        [
            'def _other_repo_impl(rctx):',
            # Reading my_repo's data.txt forces full materialization of my_repo.
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            (
                '  rctx.file("data_copy.txt",'
                ' rctx.read(rctx.path(rctx.attr.data_file)))'
            ),
            '  return rctx.repo_metadata()',
            (
                'other_repo = repository_rule(_other_repo_impl,'
                ' attrs={"data_file": attr.label()})'
            ),
        ],
    )
    self.ScratchFile(
        'main/BUILD.bazel',
        [
            'load("@my_repo//:defs.bzl", "DATA")',
            'genrule(',
            '  name = "use_" + DATA,',
            '  srcs = ["@my_repo//:data.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            ')',
        ],
    )

    data_file = os.path.join(self.RepoDir('my_repo'), 'data.txt')

    # Cold build: fetch my_repo and upload it to the remote repo contents cache.
    _, _, stderr = self.RunBazel(['build', '--nobuild', '//main:use_data'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # Restore my_repo from the cache into the overlay. Its package and .bzl
    # file are loaded from memory.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '--nobuild', '//main:use_data'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    # The lockfile is updated at the end of the first command after an expunge,
    # which invalidates the repo definitions in the next command. Let that
    # settle in a command that verifies all of the target's nodes so that the
    # following commands only observe the effect of materialization.
    _, _, stderr = self.RunBazel(['build', '--nobuild', '//main:use_data'])
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertIn(
        'Analyzed target //main:use_data (0 packages loaded, 0 targets'
        ' configured).',
        stderr,
    )

    # Fully materialize my_repo onto the local disk by fetching @other, which
    # reads one of its files.
    self.assertFalse(os.path.exists(data_file))
    self.RunBazel(['build', '--nobuild', '@other//:haha'])
    self.assertTrue(os.path.isfile(data_file))

    # Nothing has changed for //main:use_data, so nothing is reloaded or
    # analyzed again.
    _, _, stderr = self.RunBazel(['build', '--nobuild', '//main:use_data'])
    stderr = '\n'.join(stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    self.assertNotIn('will be fetched again', stderr)
    self.assertIn(
        'Analyzed target //main:use_data (0 packages loaded, 0 targets'
        ' configured).',
        stderr,
    )

  def testRunSourceExecutableWithoutMergedAnalysisAndExecution(self):
    if self.IsWindows():
      self.skipTest('requires a shell script')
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
            '  rctx.file("BUILD", "exports_files([\'tool.sh\'])")',
            '  rctx.file(',
            '    "tool.sh",',
            '    "#!/bin/sh\\necho hello from a source executable\\n",',
            '    executable = True,',
            '  )',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    args = [
        'run',
        '--noexperimental_merged_skyframe_analysis_execution',
        '@my_repo//:tool.sh',
    ]

    _, stdout, stderr = self.RunBazel(args)
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertIn('hello from a source executable', '\n'.join(stdout))

    # After expunging: cached. The executable has to be downloaded to be run.
    self.RunBazel(['clean', '--expunge'])
    _, stdout, stderr = self.RunBazel(args)
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertIn('hello from a source executable', '\n'.join(stdout))

  def _setupRepoToVendor(self):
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
    repo_dir = self.RepoDir('my_repo')
    return repo_dir[repo_dir.rfind('/') + 1 :]

  def _assertVendored(self, canonical_repo_name):
    with open(self.Path('vendor/%s/data.txt' % canonical_repo_name)) as f:
      self.assertEqual(f.read(), 'hello')
    _, _, stderr = self.RunBazel(
        ['build', '--vendor_dir=vendor', '@my_repo//:data.txt']
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testVendor_fetchedRepo(self):
    canonical_repo_name = self._setupRepoToVendor()

    _, _, stderr = self.RunBazel(
        ['vendor', '--vendor_dir=vendor', '--repo=@@' + canonical_repo_name]
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self._assertVendored(canonical_repo_name)

  def testVendor_cachedRepo(self):
    canonical_repo_name = self._setupRepoToVendor()

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(
        ['vendor', '--vendor_dir=vendor', '--repo=@@' + canonical_repo_name]
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self._assertVendored(canonical_repo_name)

  def testVendor_cachedRepoInUse(self):
    canonical_repo_name = self._setupRepoToVendor()

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: cached, with the contents of data.txt staying remote
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '--nobuild', '@my_repo//:data.txt'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    _, _, stderr = self.RunBazel(
        ['vendor', '--vendor_dir=vendor', '--repo=@@' + canonical_repo_name]
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self._assertVendored(canonical_repo_name)

  def testModTidy_cachedBuildozer(self):
    module_file = ['module(  name = "foo", version = "1.2.3")']
    self.ScratchFile('MODULE.bazel', module_file)

    # First run: buildozer is fetched and added to the cache
    self.RunBazel(['mod', 'tidy'])

    # After expunging: buildozer is cached, but it is run from disk
    self.RunBazel(['clean', '--expunge'])
    self.ScratchFile('MODULE.bazel', module_file)
    self.RunBazel(['mod', 'tidy'])

    with open(self.Path('MODULE.bazel'), 'r') as f:
      self.assertEqual(
          [
              'module(',
              '    name = "foo",',
              '    version = "1.2.3",',
              ')',
              # This newline is from ScratchFile.
              '',
          ],
          f.read().split('\n'),
      )

  def testReposWatchedTogetherAreFetchedInParallel(self):
    started_dir = tempfile.mkdtemp(dir=self._temp)
    # Succeeds only if the other repo is fetched at the same time.
    wait_for_other = self.ScratchFile(
        'wait_for_other.py',
        [
            'import pathlib, sys, time',
            'started = pathlib.Path(sys.argv[1])',
            'started.joinpath(sys.argv[2]).touch()',
            'deadline = time.monotonic() + 30',
            'while not started.joinpath(sys.argv[3]).exists():',
            '  if time.monotonic() > deadline:',
            '    sys.exit(1)',
            '  time.sleep(0.05)',
        ],
    )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'dep = use_repo_rule("//:repo.bzl", "dep")',
            'dep(name = "dep_a", id = "a", other_id = "b")',
            'dep(name = "dep_b", id = "b", other_id = "a")',
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _dep_impl(rctx):',
            '  started = %r + "/" + rctx.getenv("ROUND")' % started_dir,
            '  ids = [rctx.attr.id, rctx.attr.other_id]',
            '  result = rctx.execute([%r, %r, started] + ids)'
            % (sys.executable, wait_for_other),
            '  if result.return_code != 0:',
            '    fail("fetched alone: " + rctx.attr.id + result.stderr)',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", rctx.attr.id)',
            'dep = repository_rule(',
            '  _dep_impl,',
            '  attrs = {"id": attr.string(), "other_id": attr.string()},',
            ')',
            'def _repo_impl(rctx):',
            '  deps = [Label("@dep_a//:data.txt"), Label("@dep_b//:data.txt")]',
            '  rctx.watch(*deps)',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "".join([rctx.read(dep) for dep in deps]))',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

    def build(fetch_round):
      os.mkdir(os.path.join(started_dir, fetch_round))
      _, _, stderr = self.RunBazel(
          ['build', '@my_repo//:data.txt', '--repo_env=ROUND=' + fetch_round]
      )
      # The dependencies are fetched in every round.
      self.assertCountEqual(
          os.listdir(os.path.join(started_dir, fetch_round)), ['a', 'b']
      )
      return '\n'.join(stderr)

    # First fetch: not cached
    self.assertIn('JUST FETCHED', build('first'))

    # After expunging: cached, the remote cache checks the dependencies
    self.RunBazel(['clean', '--expunge'])
    self.assertNotIn('JUST FETCHED', build('expunged'))

    # After a restart: up to date, the marker file checks the dependencies
    self.RunBazel(['shutdown'])
    self.assertNotIn('JUST FETCHED', build('restarted'))

  def testReverseDependencyDirection_watchedTogether(self):
    # A repo may only be requested together with the others it was watched with
    # if the list of them is still the same.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "foo", deps_file = "//:foo_deps.txt")',
            'repo(name = "bar", deps_file = "//:bar_deps.txt")',
            'repo(name = "baz", deps_file = "//:baz_deps.txt")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  deps = rctx.read(rctx.attr.deps_file).splitlines()',
            '  deps = [Label(dep) for dep in deps if dep]',
            '  rctx.watch(*deps)',
            '  rctx.file("output.txt", "".join([rctx.read(dep) for dep in deps]))',
            '  rctx.file("BUILD", "exports_files([\'output.txt\'])")',
            '  print("JUST FETCHED: %s" % rctx.original_name)',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(',
            '  _repo_impl,',
            '  attrs = {"deps_file": attr.label()},',
            ')',
        ],
    )
    # Canonical labels, so that no repo mapping entry is recorded between the
    # list and the repos on it.
    forward = {
        'foo_deps.txt': ['@@+repo+baz//:output.txt', '@@+repo+bar//:output.txt'],
        'bar_deps.txt': [''],
        'baz_deps.txt': [''],
    }
    backward = {
        'foo_deps.txt': [''],
        'bar_deps.txt': ['@@+repo+baz//:output.txt', '@@+repo+foo//:output.txt'],
        'baz_deps.txt': [''],
    }

    def build(deps_files):
      for name, deps in deps_files.items():
        self.ScratchFile(name, deps)
      _, _, stderr = self.RunBazel(
          ['build', '@foo//:output.txt', '@bar//:output.txt']
      )
      return '\n'.join(stderr)

    stderr = build(forward)
    self.assertIn('JUST FETCHED: foo', stderr)

    # The marker files of the first build are checked.
    self.RunBazel(['shutdown'])
    stderr = build(backward)
    self.assertIn('JUST FETCHED: foo', stderr)
    self.assertIn('JUST FETCHED: bar', stderr)

    # The remote cache has entries for both directions.
    self.RunBazel(['clean', '--expunge'])
    self.assertNotIn('JUST FETCHED', build(forward))
    self.RunBazel(['clean', '--expunge'])
    self.assertNotIn('JUST FETCHED', build(backward))

  def testReadOrTemplateOfLabelDoesNotMaterializeRepo(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
            'reader = use_repo_rule("//:repo.bzl", "reader")',
            'reader(name = "reader", data = "@my_repo//:data.txt")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "hello")',
            '  rctx.file("other.txt", "other")',
            '  print("JUST FETCHED")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
            'def _reader_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'copy.txt\'])")',
            '  rctx.file("copy.txt", rctx.read(rctx.attr.data))',
            (
                '  rctx.template("expanded.txt", rctx.attr.data,'
                ' {"hello": "goodbye"})'
            ),
            'reader = repository_rule(',
            '  _reader_impl,',
            '  attrs = {"data": attr.label()},',
            ')',
        ],
    )
    repo_dir = self.RepoDir('my_repo')
    reader_dir = self.RepoDir('reader')

    # First fetch: not cached
    _, _, stderr = self.RunBazel(['build', '@my_repo//:data.txt'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: cached. Reading a file of the repo through its label,
    # also as a template, doesn't require the other files of the repo.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@reader//:copy.txt'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    with open(os.path.join(reader_dir, 'copy.txt')) as f:
      self.assertEqual(f.read(), 'hello')
    with open(os.path.join(reader_dir, 'expanded.txt')) as f:
      self.assertEqual(f.read(), 'goodbye')
    self.assertFalse(os.path.exists(os.path.join(repo_dir, 'other.txt')))

  def testSymlinkTargetSpelledWithDifferentCase(self):
    # On a case-insensitive file system, a symlink resolves even if its target
    # is spelled with different case than the directory it points to.
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    if not os.path.exists(self.Path('module.BAZEL')):
      self.skipTest('requires a case-insensitive file system')
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'link/data.txt\'])")',
            '  rctx.file("real/data.txt", "hello")',
            '  rctx.symlink("REAL", "link")',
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
            '  srcs = ["@my_repo//:link/data.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            ')',
        ],
    )

    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

    # After expunging: not cached. The contents of a cached repo are served
    # from memory, where names only match exactly and the symlink wouldn't
    # resolve.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

  def testDanglingSymlinkTargetSpelledWithDifferentCase(self):
    # A symlink that doesn't resolve on disk doesn't keep a repo out of the
    # cache, even if the part of its target that exists is spelled with
    # different case than the directory it refers to.
    if self.IsWindows():
      self.skipTest('whether symlinks are cached depends on user privileges')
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
            '  rctx.file("BUILD", "exports_files([\'real/data.txt\'])")',
            '  rctx.file("real/data.txt", "hello")',
            '  rctx.symlink("REAL/missing", "dangling")',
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
            '  srcs = ["@my_repo//:real/data.txt"],',
            '  outs = ["out.txt"],',
            '  cmd = "cat $< > $@",',
            ')',
        ],
    )

    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # After expunging: cached
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '//main:use_data'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    with open(self.Path('bazel-bin/main/out.txt')) as f:
      self.assertEqual(f.read(), 'hello')

  def testUnusedSymlinkLoop(self):
    self.doTestUnusedSymlinks(['  rctx.symlink("loop", "loop")'])

  def testUnusedSymlinkThroughParentOfSymlinkedDirectory(self):
    # The target of "through_parent" resolves on disk, where ".." refers to the
    # parent of the directory that "jump" points to, but not after it has been
    # normalized to "real".
    self.doTestUnusedSymlinks([
        '  rctx.file("actual/sub/file", "")',
        '  rctx.file("actual/real/file", "")',
        '  rctx.symlink("actual/sub", "jump")',
        '  rctx.execute(["ln", "-s", "jump/../real", "through_parent"])',
        '  rctx.symlink("through_parent/file", "link")',
    ])

  def doTestUnusedSymlinks(self, symlink_lines):
    if self.IsWindows():
      self.skipTest('requires Unix symlinks')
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
        ]
        + symlink_lines
        + [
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

    # The repo can be used both when it has just been fetched and after
    # expunging, whether it is cached or not.
    for _ in range(2):
      self.RunBazel(['build', '//main:use_data'])
      with open(self.Path('bazel-bin/main/out.txt')) as f:
        self.assertEqual(f.read(), 'hello')
      self.RunBazel(['clean', '--expunge'])


if __name__ == '__main__':
  absltest.main()
