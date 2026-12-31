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

from concurrent import futures
import hashlib
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time

from absl.testing import absltest
from src.test.py.bazel import test_base
from src.test.py.bazel.bzlmod.test_utils import read
from src.test.py.bazel.bzlmod.test_utils import read_fetch_events

# The inputs that Bazel can't tell apart if one of them changed.
PREDECLARED_INPUTS = (
    'Bazel version, flags, host OS and architecture, symlink support, repo rule'
    ' definition, repo mapping, attributes'
)


class RepoContentsCacheTest(test_base.TestBase):

  def assertNoUnexpectedWarning(self, stderr):
    # On Windows, gRPC and Abseil may occasionally output harmless log
    # initialization warnings during Bazel startup (e.g., "WARNING: All log
    # messages before absl::InitializeLog() ...").
    # We explicitly ignore this benign warning to avoid false-positive test
    # failures.
    for line in stderr.splitlines():
      if 'WARNING' in line:
        if (
            'All log messages before absl::InitializeLog() is called are'
            ' written to STDERR'
            not in line
        ):
          self.fail('Unexpected warning found: ' + line)

  def setUp(self):
    test_base.TestBase.setUp(self)
    self.repo_contents_cache = tempfile.mkdtemp(dir=self._tests_root).replace(
        '\\', '/'
    )
    self.ScratchFile('.bazelrc', ['build --verbose_failures'])
    # The test harness disables the repo contents cache in its own bazelrc,
    # which takes precedence over the workspace .bazelrc.
    with open(self._test_bazelrc, 'at') as f:
      f.write('common --repo_contents_cache=%s\n' % self.repo_contents_cache)

  def hasCacheEntry(self):
    return bool(self.recordedInputsFiles())

  def sleepUntilCacheEmpty(self):
    """Waits until garbage collection has deleted all entries.

    When a command ends, it marks the entries that its server uses as used. So
    even for a maximum age of 1 ms, the idle delay must be longer than that and
    the resolution of file times, or these entries are too new and stay. The
    server ignores fractions of a second in idle delays, so use 1 s.

    There is no deadline: if this never happens, the test times out.
    """
    while self.hasCacheEntry():
      time.sleep(0.1)

  def waitUntil(self, condition):
    """Waits for what a Bazel server does once the command has ended.

    Only the timeout of the test limits this, since how long it takes depends on
    the load of the machine.
    """
    while not condition():
      time.sleep(0.1)

  def runBazelAndWaitForGc(self, args):
    """Runs Bazel and waits until its server has run the idle cache GC.

    The server logs to a named pipe. Reading from it blocks until the server
    logs that the GC has ended, successfully or not, or the server has exited,
    so this needs no time limit. Not for Windows, which has no such files.

    Args:
      args: the arguments of Bazel, without startup options.

    Returns:
      What the server logged during the GC.
    """
    log_dir = tempfile.mkdtemp(dir=self._tests_root)
    pipe = os.path.join(log_dir, 'server_log')
    os.mkfifo(pipe)
    logging_config = os.path.join(log_dir, 'logging.properties')
    with open(logging_config, 'w') as f:
      f.write(
          'handlers=java.util.logging.FileHandler\n'
          'java.util.logging.FileHandler.pattern=%s\n'
          'java.util.logging.FileHandler.formatter='
          'java.util.logging.SimpleFormatter\n' % pipe
      )
    logging_flag = '-Djava.util.logging.config.file=' + logging_config
    task = 'Repo contents cache garbage collection idle task '

    def ReadUntilGcEnds(log):
      gc_log = ''
      for line in log:
        if task + 'started' in line:
          gc_log = line
        elif gc_log:
          gc_log += line
          if task in line:
            return gc_log
      return gc_log + 'the server exited before the end of the GC'

    # Without O_NONBLOCK, this would wait for the server to open the pipe.
    read_fd = os.open(pipe, os.O_RDONLY | os.O_NONBLOCK)
    os.set_blocking(read_fd, True)
    # The reader sees the end of the file while nobody has the pipe open for
    # writing, so keep it open until the server has it open or failed to start.
    write_fd = os.open(pipe, os.O_WRONLY)
    with open(read_fd, 'r') as log, futures.ThreadPoolExecutor(1) as executor:
      # Read while the command runs: a full pipe would block the server.
      gc_end = executor.submit(ReadUntilGcEnds, log)
      try:
        self.RunBazel(['--host_jvm_args=' + logging_flag] + args)
      finally:
        os.close(write_fd)
      gc_log = gc_end.result()
      self.assertIn(task + 'finished', gc_log)
      return gc_log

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

  def testLockNotAcquirable_failsWithClearError(self):
    self.ScratchFile('MODULE.bazel')
    self.ScratchFile('BUILD.bazel')
    # A directory in place of the lock file makes acquiring the lock fail.
    lock_path = os.path.join(self.repo_contents_cache, 'dx1', 'gc_lock')
    os.makedirs(lock_path)

    try:
      exit_code, _, stderr = self.RunBazel(
          ['build', '//...'], allow_failure=True
      )
      stderr = '\n'.join(stderr)
      self.assertEqual(exit_code, 2)
      self.assertIn('Could not acquire lock on the repo contents cache', stderr)
      self.assertIn('--repo_contents_cache=', stderr)
    finally:
      # Let the shutdown in tearDown acquire the lock, even if an assertion
      # above fails.
      os.rmdir(lock_path)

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

  def testRefetchOnlyReloadsChangedPackages(self):
    def write_module_file(unused, comment):
      self.ScratchFile(
          'MODULE.bazel',
          [
              'repo = use_repo_rule("//:repo.bzl", "repo")',
              'repo(name = "my_repo", unused = %d, comment = "%s")'
              % (unused, comment),
          ],
      )

    def assert_loaded(expected, fetched):
      _, _, stderr = self.RunBazel(['build', '--nobuild', '//:all'])
      stderr = '\n'.join(stderr)
      self.assertIn('Analyzed target //:all (%s).' % expected, stderr)
      if fetched:
        self.assertIn('JUST FETCHED', stderr)
      else:
        self.assertNotIn('JUST FETCHED', stderr)
      self.assertNoUnexpectedWarning(stderr)

    nothing = '0 packages loaded, 0 targets configured'
    self.ScratchFile(
        'BUILD.bazel', ['filegroup(name = "all", srcs = ["@my_repo//:all"])']
    )
    repo_bzl = [
        'def _repo_impl(rctx):',
        '  print("JUST FETCHED")',
        (
            '  rctx.file("REPO.bazel", "repo(default_visibility ='
            " ['//visibility:public'])\")"
        ),
        '  rctx.file("defs.bzl", "NAME = \'lib\'")',
        (
            '  rctx.file("BUILD", "filegroup(name = \'all\', srcs ='
            " ['//a:lib', '//b:lib'])\")"
        ),
        (
            "  content = \"load('//:defs.bzl', 'NAME')\\nfilegroup(name ="
            ' NAME)\\n"'
        ),
        '  rctx.file("a/BUILD", "# " + rctx.attr.comment + "\\n" + content)',
        '  rctx.file("b/BUILD", content)',
        '  return rctx.repo_metadata(reproducible=True)',
        'repo = repository_rule(',
        '    _repo_impl,',
        '    attrs = {"unused": attr.int(), "comment": attr.string()},',
        ')',
    ]
    self.ScratchFile('repo.bzl', repo_bzl)
    write_module_file(unused=1, comment='1')
    self.RunBazel(['build', '--nobuild', '//:all'])

    # A forced fetch adds another entry for the same inputs.
    _, _, stderr = self.RunBazel(['fetch', '--repo=@my_repo', '--force'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    assert_loaded(nothing, fetched=False)

    # New predeclared inputs miss the cache, but yield the same contents.
    write_module_file(unused=2, comment='1')
    assert_loaded(nothing, fetched=True)
    self.ScratchFile('repo.bzl', ['# A comment.'] + repo_bzl)
    assert_loaded(nothing, fetched=True)

    # The previous predeclared inputs hit another entry with the same contents.
    self.ScratchFile('repo.bzl', repo_bzl)
    assert_loaded(nothing, fetched=False)

    # Only the package with new contents and its reverse dependencies are
    # affected.
    write_module_file(unused=2, comment='2')
    assert_loaded('1 packages loaded, 3 targets configured', fetched=True)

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

  def testProfileExplainsFetch(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile('data.txt', ['one'])
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  rctx.getenv("LOLOL")',
            '  rctx.watch(Label("@//:data.txt"))',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl, environ=["DECLARED"],'
            ' attrs={"value": attr.string()})',
        ],
    )
    profile = self.Path('profile.json')

    def build_and_get_events(value, *args, declared='secret_a'):
      _, _, stderr = self.RunBazel(
          ['build', '@my_repo//:haha', '--profile=' + profile, *args],
          env_add={'LOLOL': value, 'DECLARED': declared},
      )
      # The reasons are only in the profile, and values of environment variables
      # aren't even there since they can be secret.
      self.assertNotIn('repo contents cache', '\n'.join(stderr))
      self.assertNotIn(b'secret_', read(profile))
      return [e for e in read_fetch_events(profile) if '@@+repo+my_repo' in e]

    prefix = 'Fetching @@+repo+my_repo: '
    cache_prefix = prefix + 'local repo contents cache: '
    predeclared_inputs = (
        PREDECLARED_INPUTS + ', environment variables DECLARED'
    )
    self.assertEqual(
        build_and_get_events('secret_one'),
        [cache_prefix + 'no entry for the current ' + predeclared_inputs],
    )
    self.assertEqual(
        build_and_get_events('secret_two'),
        [cache_prefix + 'environment variable LOLOL changed'],
    )
    # Both entries are outdated for the same reason.
    self.assertEqual(
        build_and_get_events('secret_three'),
        [cache_prefix + 'environment variable LOLOL changed'],
    )
    # Neither a cache hit nor an up-to-date repo is fetched.
    self.assertEqual(build_and_get_events('secret_one'), [])
    self.assertEqual(build_and_get_events('secret_one'), [])

    no_cache = '--repo_contents_cache='
    self.RunBazel(['clean', '--expunge'])
    self.assertEqual(
        build_and_get_events('secret_one', no_cache),
        [prefix + "repo hasn't been fetched yet"],
    )
    self.assertEqual(
        build_and_get_events('secret_two', no_cache),
        [prefix + 'environment variable LOLOL changed'],
    )
    self.ScratchFile('data.txt', ['two'])
    self.assertEqual(
        build_and_get_events('secret_two', no_cache),
        [prefix + 'file info or contents of @@//data.txt changed'],
    )
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo", value = "new")',
        ],
    )
    self.assertEqual(
        build_and_get_events('secret_two', no_cache),
        [prefix + 'one of these changed: ' + predeclared_inputs],
    )
    self.assertEqual(
        build_and_get_events('secret_two', no_cache, declared='secret_b'),
        [prefix + 'one of these changed: ' + predeclared_inputs],
    )

    # The inputs are the same, but the marker file is damaged.
    _, stdout, _ = self.RunBazel(['info', 'output_base'])
    self.RunBazel(['shutdown'])
    marker = stdout[0].strip() + '/external/@+repo+my_repo.marker'
    with open(marker, 'a') as f:
      f.write('damaged\n')
    self.assertEqual(
        build_and_get_events('secret_two', no_cache, declared='secret_b'),
        [prefix + 'malformed marker file entry encountered'],
    )
    self.RunBazel(['shutdown'])
    with open(marker, 'w'):
      pass
    self.assertEqual(
        build_and_get_events('secret_two', no_cache, declared='secret_b'),
        [
            prefix
            + 'malformed marker file, for example empty or with CRLF line'
            ' endings'
        ],
    )

  def testProfileExplainsFetchAfterRepoMappingChange(self):
    for module in ('foo', 'bar'):
      self.ScratchFile(
          module + '/MODULE.bazel', ['module(name = "%s")' % module]
      )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'DATA = Label("@data")',
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    profile = self.Path('profile.json')

    def build_and_get_events(foo_repo_name, bar_repo_name):
      self.ScratchFile(
          'MODULE.bazel',
          [
              'repo = use_repo_rule("//:repo.bzl", "repo")',
              'repo(name = "my_repo")',
              'bazel_dep(name = "foo", repo_name = "%s")' % foo_repo_name,
              'local_path_override(module_name = "foo", path = "foo")',
              'bazel_dep(name = "bar", repo_name = "%s")' % bar_repo_name,
              'local_path_override(module_name = "bar", path = "bar")',
          ],
      )
      self.RunBazel([
          'build',
          '@my_repo//:haha',
          '--profile=' + profile,
          '--repo_contents_cache=',
      ])
      return [e for e in read_fetch_events(profile) if '@@+repo+my_repo' in e]

    prefix = 'Fetching @@+repo+my_repo: '
    self.assertEqual(
        build_and_get_events('data', 'bar'),
        [prefix + "repo hasn't been fetched yet"],
    )
    # Only the repo that @data refers to changes.
    self.assertEqual(
        build_and_get_events('foo', 'data'),
        [prefix + 'one of these changed: ' + PREDECLARED_INPUTS],
    )

  def testProfileExplainsForcedFetch(self):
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
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.RunBazel(['build', '@my_repo//:haha'])

    profile = self.Path('profile.json')
    self.RunBazel(
        ['fetch', '--force', '--repo=@my_repo', '--profile=' + profile]
    )
    self.assertIn(
        'Fetching @@+repo+my_repo: the command forces a fetch',
        read_fetch_events(profile),
    )

  def testProfileExplainsFetchAfterRecordedInputsDisappeared(self):
    if self.IsWindows():
      self.skipTest('Requires creating symlinks')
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
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.RunBazel(['build', '@my_repo//:haha'])
    recorded_inputs = os.readlink(self.repoDir('my_repo')) + '.recorded_inputs'
    self.RunBazel(['clean', '--expunge'])

    # Like a file that is deleted after Bazel listed the cache, a dangling
    # symlink is listed but doesn't exist.
    os.remove(recorded_inputs)
    os.symlink('missing', recorded_inputs)

    profile = self.Path('profile.json')
    self.RunBazel(['build', '@my_repo//:haha', '--profile=' + profile])
    self.assertEqual(
        [e for e in read_fetch_events(profile) if '@@+repo+my_repo' in e],
        [
            'Fetching @@+repo+my_repo: local repo contents cache: the recorded'
            ' inputs of an entry are missing'
        ],
    )

  def testProfileExplainsWhyRepoIsNotCached(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'cached = use_repo_rule("//:repo.bzl", "cached")',
            'cached(name = "cached")',
            'not_reproducible = use_repo_rule("//:repo.bzl",'
            ' "not_reproducible")',
            'not_reproducible(name = "not_reproducible")',
            'local = use_repo_rule("//:repo.bzl", "local")',
            'local(name = "local")',
            'linking = use_repo_rule("//:repo.bzl", "linking")',
            'linking(name = "linking")',
        ],
    )
    self.ScratchFile('BUILD.bazel')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _cached_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  return rctx.repo_metadata(reproducible=True)',
            'cached = repository_rule(_cached_impl)',
            'local = repository_rule(_cached_impl, local = True)',
            '',
            'def _not_reproducible_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            'not_reproducible = repository_rule(_not_reproducible_impl)',
            '',
            'def _linking_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  cached = rctx.path(Label("@cached//:BUILD")).dirname',
            '  rctx.symlink(cached, "link_a")',
            '  rctx.symlink(cached, "link_b")',
            '  return rctx.repo_metadata(reproducible=True)',
            'linking = repository_rule(_linking_impl)',
        ],
    )
    repos = ['cached', 'linking', 'local', 'not_reproducible']

    def build_and_get_events(*args):
      profile = self.Path('profile.json')
      self.RunBazel(
          ['build', '--profile=' + profile, *args]
          + ['@%s//:haha' % repo for repo in repos]
      )
      return sorted(
          e
          for e in read_fetch_events(profile)
          if e.startswith('Not caching ')
          and any('@@+%s+%s' % (repo, repo) in e for repo in repos)
      )

    linking, local, not_reproducible = build_and_get_events()
    # Without support for symlinks, the target stays absolute on Windows.
    target = '.+' if self.IsWindows() else r'\.\./\+cached\+cached'
    self.assertRegex(
        linking,
        r'^Not caching @@\+linking\+linking locally: symlink link_a -> '
        + target
        + r" isn't portable \(and 1 more\)$",
    )
    self.assertEqual(
        local, 'Not caching @@+local+local: the repo rule is local'
    )
    self.assertEqual(
        not_reproducible,
        "Not caching @@+not_reproducible+not_reproducible: the repo rule didn't"
        ' return repo_metadata(reproducible = True)',
    )

    # Nothing to explain if there is no cache.
    self.RunBazel(['clean', '--expunge'])
    self.assertEmpty(build_and_get_events('--repo_contents_cache='))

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

  def testConcurrentFetchesInTwoServersAddOneEntry(self):
    dir_a = self.ScratchDir('a')
    dir_b = self.ScratchDir('b')
    log = os.path.join(self._temp, 'b.log')
    # While A fetches the repo, fetch it in B. Neither the script nor what it
    # does is an input of the repo.
    during_fetch = self.ScratchFile(
        'during_fetch.py',
        [
            'import os',
            'import subprocess',
            'import sys',
            'if not os.path.exists(%r):' % log,
            '  with open(%r, "wb") as log:' % log,
            '    sys.exit(subprocess.call(',
            '        [',
            '            %r,' % self.Rlocation('io_bazel/src/bazel'),
            '            %r,' % ('--bazelrc=' + self._test_bazelrc),
            '            "build",',
            '            "@my_repo//:haha",',
            '        ],',
            '        cwd=%r,' % dir_b,
            '        stdin=subprocess.DEVNULL,',
            '        stdout=log,',
            '        stderr=log,',
            '    ))',
        ],
    )
    for d in ['a', 'b']:
      self.ScratchFile(
          d + '/MODULE.bazel',
          [
              'repo = use_repo_rule("//:repo.bzl", "repo")',
              'repo(name = "my_repo")',
          ],
      )
      self.ScratchFile(d + '/BUILD.bazel')
      self.ScratchFile(
          d + '/repo.bzl',
          [
              'def _repo_impl(rctx):',
              '  result = rctx.execute([%s, %s])'
              % (json.dumps(sys.executable), json.dumps(during_fetch)),
              '  if result.return_code:',
              '    fail(result.stderr)',
              '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
              '  print("JUST FETCHED")',
              '  return rctx.repo_metadata(reproducible=True)',
              'repo = repository_rule(_repo_impl)',
          ],
      )

    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_a)

    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    with open(log, 'rt') as f:
      self.assertIn('JUST FETCHED', f.read())
    repo_dir_a = self.repoDir('my_repo', cwd=dir_a)
    self.assertRepoCached(repo_dir_a)
    self.assertTrue(os.path.exists(os.path.join(repo_dir_a, 'BUILD')))
    contents_dir = os.path.realpath(repo_dir_a)
    self.assertEqual(
        contents_dir, os.path.realpath(self.repoDir('my_repo', cwd=dir_b))
    )
    # Only entries with the same key are next to each other. The cache also
    # holds entries of other repos.
    entries = [
        name
        for name in os.listdir(os.path.dirname(contents_dir))
        if name.endswith('.recorded_inputs')
    ]
    self.assertLen(entries, 1)

    # A new server doesn't fetch the repo again.
    self.RunBazel(['shutdown'], cwd=dir_a)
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
        '--repo_contents_cache_gc_idle_delay=1s',
        '@my_repo//:haha',
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # GC'd while server is alive: not cached, but also no crash
    self.sleepUntilCacheEmpty()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNoUnexpectedWarning(stderr)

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
        '--repo_contents_cache_gc_idle_delay=1s',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))

    # GC'd while server is alive: not cached, but also no crash
    self.sleepUntilCacheEmpty()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNoUnexpectedWarning(stderr)

  def privateRepositoryCache(self):
    """Returns a flag for tests of the free space limit.

    It also deletes from the repository cache, which can be shared with other
    tests.
    """
    return '--repository_cache=' + self.ScratchDir('download_cache')

  def testGc_minFreeSpace(self):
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

    # No disk has this much free space. The check doesn't wait for the default
    # idle delay.
    args = [
        'build',
        self.privateRepositoryCache(),
        '--repo_contents_cache_gc_min_free_space=1000000T',
        '@my_repo//:haha',
    ]
    _, _, stderr = self.RunBazel(args)
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertRegex(stderr, 'its disk has only .* in total')

    # A server of another output base deletes it: not cached, but also no crash
    entry = os.readlink(self.repoDir('my_repo'))
    self.RunBazel(['shutdown'])
    self.RunBazel([self.otherOutputBase()] + args[:-1])
    self.waitUntil(lambda: not os.path.exists(entry))
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNoUnexpectedWarning(stderr)

  def setUpVersionedRepo(self):
    # The .bzl file is in another module, since one in the main repo is loaded
    # again when @foo becomes another repo. That sets up all its repos again.
    self.ScratchFile('repos/MODULE.bazel', ['module(name = "repos")'])
    self.ScratchFile('repos/BUILD.bazel')
    self.ScratchFile(
        'repos/repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            '  print("JUST FETCHED " + rctx.original_name)',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
            'def _ext_impl(mctx):',
            '  repo(name = "bar")',
            '  repo(name = "baz")',
            '  for tag in mctx.modules[0].tags.foo:',
            '    repo(name = "foo-" + tag.version)',
            'ext = module_extension(',
            '  _ext_impl,',
            '  tag_classes = {',
            '    "foo": tag_class(attrs = {"version": attr.string()}),',
            '  },',
            ')',
        ],
    )

  def useVersion(self, version):
    """Makes @foo a repo whose canonical name contains the given version."""
    self.ScratchFile(
        'MODULE.bazel',
        [
            'bazel_dep(name = "repos")',
            'local_path_override(module_name = "repos", path = "repos")',
            'ext = use_extension("@repos//:repo.bzl", "ext")',
            'ext.foo(version = "%s")' % version,
            'use_repo(ext, "bar", "baz", foo = "foo-%s")' % version,
        ],
    )

  def otherOutputBase(self):
    """Returns the startup option for a new output base, which links no entry."""
    return '--output_base=' + tempfile.mkdtemp(dir=self._tests_root)

  def addUnusedEntry(self):
    """Adds two entries that no server uses and returns the contents of one.

    The size limit deletes the most recently used entry first and then the
    others, oldest first. So the returned one, which looks like the second most
    recently used one, is deleted last.
    """
    for name, mtime in (('e', 4000000000), ('f', 3999999999)):
      entry = os.path.join(self.repo_contents_cache, 'dx1', name * 64)
      contents = os.path.join(entry, '00000000-0000-0000-0000-000000000000')
      os.makedirs(contents)
      with open(os.path.join(contents, 'file'), 'wt') as f:
        f.write('unused')
      recorded_inputs = contents + '.recorded_inputs'
      with open(recorded_inputs, 'wt'):
        pass
      os.utime(recorded_inputs, (mtime, mtime))
    return contents

  def deleteUnusedEntries(self, command='help'):
    """Deletes all entries that the size limit may delete."""
    unused = self.addUnusedEntry()
    self.RunBazel([
        command,
        '--repo_contents_cache_gc_max_size=1',
        '--repo_contents_cache_gc_idle_delay=0',
    ])
    self.waitUntil(lambda: not os.path.exists(unused))

  def testGc_maxSize_deletesEntriesOfReposThatNoLongerExist(self):
    self.setUpVersionedRepo()
    self.useVersion('1.0')
    self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    old_foo = os.readlink(self.repoDir('foo'))
    bar = os.readlink(self.repoDir('bar'))

    self.useVersion('1.1')
    self.RunBazel(['build', '@foo//:haha'])
    new_foo = os.readlink(self.repoDir('foo'))
    self.assertNotEqual(old_foo, new_foo)
    self.deleteUnusedEntries()

    self.assertFalse(os.path.exists(old_foo))
    self.assertTrue(os.path.exists(new_foo))
    # The last build didn't need @bar, but it still exists.
    self.assertTrue(os.path.exists(bar))
    _, _, stderr = self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testGc_maxSize_deletesTheEntryOfARequestedRepoThatNoLongerExists(self):
    self.setUpVersionedRepo()
    self.useVersion('1.0')
    self.RunBazel(['build', '@foo//:haha'])
    old_foo_dir = self.repoDir('foo')
    old_foo = os.readlink(old_foo_dir)

    self.useVersion('1.1')
    exit_code, _, stderr = self.RunBazel(
        ['build', '@@%s//:haha' % os.path.basename(old_foo_dir)],
        allow_failure=True,
    )
    self.assertNotEqual(exit_code, 0)
    self.assertIn('is not defined', '\n'.join(stderr))
    self.deleteUnusedEntries()

    self.assertFalse(os.path.exists(old_foo))

  def testGc_maxSize_keepsTheEntryOfARepoThatCameBack(self):
    self.setUpVersionedRepo()
    self.useVersion('1.0')
    self.RunBazel(['build', '@foo//:haha'])
    foo = os.readlink(self.repoDir('foo'))
    # Unlike a build, a query leaves the values of the old repo in Skyframe.
    self.useVersion('1.1')
    self.RunBazel(['query', '@bar//:haha'])

    self.useVersion('1.0')
    _, _, stderr = self.RunBazel(['build', '@foo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.deleteUnusedEntries()

    self.assertTrue(os.path.exists(foo))

  def testGc_minFreeSpace_newServerKeepsLinkedEntries(self):
    self.setUpVersionedRepo()
    self.useVersion('1.0')
    self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    foo = os.readlink(self.repoDir('foo'))
    bar = os.readlink(self.repoDir('bar'))
    self.RunBazel(['shutdown'])

    unused = self.addUnusedEntry()
    # With --batch, only the checks during the command can delete entries, such
    # as the one before @baz is fetched.
    _, _, stderr = self.RunBazel([
        '--batch',
        'build',
        self.privateRepositoryCache(),
        '--repo_contents_cache_gc_min_free_space=1000000T',
        '@baz//:haha',
    ])

    self.assertIn('JUST FETCHED baz', '\n'.join(stderr))
    self.assertFalse(os.path.exists(unused))
    self.assertTrue(os.path.exists(foo))
    self.assertTrue(os.path.exists(bar))
    _, _, stderr = self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

  def testGc_maxSize_newServerKeepsLinkedEntries(self):
    self.setUpVersionedRepo()
    self.useVersion('1.0')
    self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    foo = os.readlink(self.repoDir('foo'))
    bar = os.readlink(self.repoDir('bar'))
    self.RunBazel(['shutdown'])

    self.deleteUnusedEntries('info')

    self.assertTrue(os.path.exists(foo))
    self.assertTrue(os.path.exists(bar))

    # Once the server knows that a repo no longer exists, its entry can go.
    self.useVersion('1.1')
    _, _, stderr = self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    self.assertNotIn('JUST FETCHED bar', '\n'.join(stderr))
    self.deleteUnusedEntries()

    self.assertFalse(os.path.exists(foo))
    self.assertTrue(os.path.exists(bar))

  def testGc_maxSize_newServerDeletesEntriesOfReposThatNoLongerExist(self):
    self.setUpVersionedRepo()
    self.useVersion('1.0')
    self.RunBazel(['build', '@foo//:haha', '@bar//:haha'])
    old_foo = os.readlink(self.repoDir('foo'))
    bar = os.readlink(self.repoDir('bar'))
    self.RunBazel(['shutdown'])

    # The size is only checked after this command, which adds the new @foo.
    self.useVersion('1.1')
    self.RunBazel(
        ['build', '--repo_contents_cache_gc_max_size=1', '@foo//:haha']
    )

    self.waitUntil(lambda: not os.path.exists(old_foo))
    self.assertTrue(os.path.exists(bar))
    self.assertTrue(os.path.exists(os.readlink(self.repoDir('foo'))))

  def testGc_minFreeSpace_downloadCacheDuringCommand(self):
    archive = self.ScratchFile('data.txt', ['data'])
    with open(archive, 'rb') as f:
      sha256 = hashlib.sha256(f.read()).hexdigest()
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
            '  rctx.download("%s", "data.txt", sha256 = "%s")'
            % (pathlib.Path(archive).as_uri(), sha256),
            '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    entry = os.path.join(
        self.Path('download_cache'),
        'content_addressable',
        'sha256',
        sha256,
        'file',
    )
    # With --batch, nothing checks the free space after the command.
    args = [
        '--batch',
        'build',
        self.privateRepositoryCache(),
        '--repo_contents_cache=',
    ]

    self.RunBazel(args + ['@my_repo//:haha'])
    self.assertTrue(os.path.exists(entry))

    self.RunBazel(['clean', '--expunge'])
    self.RunBazel(
        args
        + ['--repo_contents_cache_gc_min_free_space=1000000T', '@my_repo//:haha']
    )
    self.assertFalse(os.path.exists(entry))

  def testGc_minFreeSpace_afterOptionParsingFailed(self):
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
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.RunBazel(['build', '@my_repo//:haha'])
    entry = os.readlink(self.repoDir('my_repo'))
    self.assertTrue(os.path.exists(entry))
    for recorded_inputs in self.recordedInputsFiles():
      os.utime(recorded_inputs, (1000000000, 1000000000))
    # A server of this output base would keep the entry.
    self.RunBazel(['shutdown'])

    # The command fails while it parses its options, before it fetches a repo,
    # which would check the free space too. If nothing checked it, a full disk
    # that makes option parsing fail would stay full.
    exit_code, _, stderr = self.RunBazel(
        [
            self.otherOutputBase(),
            'build',
            self.privateRepositoryCache(),
            '--repo_contents_cache_gc_min_free_space=1000000T',
            '--//:undefined=1',
            '@my_repo//:haha',
        ],
        allow_failure=True,
    )
    self.assertNotEqual(exit_code, 0)
    self.assertIn('Error loading option //:undefined', '\n'.join(stderr))
    self.waitUntil(lambda: not os.path.exists(entry))

  def setUpRepoUsedByAction(self):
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
            (
                '    srcs = ["@my_repo//:data.txt", "@my_repo//:lib",'
                ' "@my_repo//sub"],'
            ),
            '    outs = ["out.txt"],',
            '    cmd = "cat $(location @my_repo//:data.txt) > $@",',
            ')',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  print("JUST FETCHED")',
            (
                '  rctx.file("REPO.bazel", "repo(default_visibility ='
                " ['//visibility:public'])\")"
            ),
            '  rctx.file("defs.bzl", "NAME = \'lib\'")',
            '  rctx.file(',
            '      "BUILD",',
            "      \"load(':defs.bzl', 'NAME')\\nfilegroup(name = NAME)\\n\"",
            '      + "exports_files([\'data.txt\'])",',
            '  )',
            (
                '  rctx.file("sub/BUILD", "filegroup(name = \'sub\', srcs ='
                " glob(['*.txt']))\")"
            ),
            '  rctx.file("sub/x.txt", "x")',
            '  rctx.file("data.txt", "contents")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )

  def assertBuildSucceedsWithoutReloading(self, extra_args, expect_fetch):
    _, _, stderr = self.RunBazel(['build', '//:gen'] + extra_args)
    stderr = '\n'.join(stderr)
    self.assertIn(
        'Analyzed target //:gen (0 packages loaded, 0 targets configured).',
        stderr,
    )
    if expect_fetch:
      self.assertIn('JUST FETCHED', stderr)
    else:
      self.assertNotIn('JUST FETCHED', stderr)
    self.assertNoUnexpectedWarning(stderr)
    with open(self.Path('bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'contents')

  def doTestGcWithRunningServer(self, extra_args):
    self.setUpRepoUsedByAction()
    self.RunBazel(['build', '//:gen'] + extra_args)

    # The entries that the running server links to are garbage collected.
    self.RunBazel(
        [
            'build',
            '--repo_contents_cache_gc_max_age=1ms',
            '--repo_contents_cache_gc_idle_delay=1s',
            '//:gen',
        ]
        + extra_args
    )
    self.sleepUntilCacheEmpty()

    # The repo is fetched again, but its contents are unchanged.
    self.assertBuildSucceedsWithoutReloading(extra_args, expect_fetch=True)
    self.assertBuildSucceedsWithoutReloading(extra_args, expect_fetch=False)

  def testGcWithRunningServer(self):
    self.doTestGcWithRunningServer([])

  def testGcWithRunningServer_withoutCheckExternalRepositoryFiles(self):
    self.doTestGcWithRunningServer(
        ['--noexperimental_check_external_repository_files']
    )

  def testGcWithRunningServer_withoutCheckExternalOtherFiles(self):
    self.doTestGcWithRunningServer(
        ['--noexperimental_check_external_other_files']
    )

  def startWorkerThatUsesRepo(self):
    """Builds //:out with a worker that keeps using a file in @my_repo.

    Returns:
      The arguments that build it, and the cache entry of @my_repo.
    """
    self.AddBazelDep('rules_java')
    with open(self.Path('MODULE.bazel'), 'a') as f:
      f.write('repo = use_repo_rule("//:repo.bzl", "repo")\n')
      f.write('repo(name = "my_repo")\n')
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data.txt\'])")',
            '  rctx.file("data.txt", "contents")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'defs.bzl',
        [
            'def _impl(ctx):',
            '    out = ctx.actions.declare_file(ctx.label.name)',
            "    flags = ctx.actions.declare_file(ctx.label.name + '.flags')",
            "    ctx.actions.write(flags, '')",
            '    ctx.actions.run(',
            '        executable = ctx.executable._tool,',
            '        arguments = [',
            '            ctx.file.data.path,',
            '            out.path,',
            "            '@' + flags.path,",
            '        ],',
            '        inputs = [ctx.file.src, ctx.file.data, flags],',
            '        outputs = [out],',
            "        mnemonic = 'ReadData',",
            '        execution_requirements = {',
            "            'supports-workers': '1',",
            "            'requires-worker-protocol': 'json',",
            '        },',
            '    )',
            '    return DefaultInfo(files = depset([out]))',
            'read_data = rule(',
            '    implementation = _impl,',
            '    attrs = {',
            "        'src': attr.label(allow_single_file = True),",
            "        'data': attr.label(allow_single_file = True),",
            "        '_tool': attr.label(",
            "            default = '//:tool',",
            "            cfg = 'exec',",
            '            executable = True,',
            '        ),',
            '    },',
            ')',
        ],
    )
    self.ScratchFile(
        'BUILD.bazel',
        [
            'load("@rules_java//java:java_binary.bzl", "java_binary")',
            'load(":defs.bzl", "read_data")',
            'java_binary(',
            '    name = "tool",',
            '    srcs = ["Tool.java"],',
            '    main_class = "Tool",',
            ')',
            'read_data(',
            '    name = "out",',
            '    src = "src.txt",',
            '    data = "@my_repo//:data.txt",',
            ')',
        ],
    )
    # Resolves the path once, as a JVM does with its java.home.
    self.ScratchFile(
        'Tool.java',
        [
            'import java.nio.file.*;',
            'import java.util.Scanner;',
            'public class Tool {',
            '  public static void main(String[] args) throws Exception {',
            '    Path data = Path.of(args[0]).toRealPath();',
            '    Scanner requests = new Scanner(System.in);',
            '    while (requests.hasNextLine()) {',
            '      requests.nextLine();',
            '      Files.copy(data, Path.of(args[1]));',
            '      System.out.println("{\\"exitCode\\": 0}");',
            '    }',
            '  }',
            '}',
        ],
    )
    args = ['build', '--strategy=ReadData=worker', '//:out']
    self.ScratchFile('src.txt', ['1'])
    _, _, stderr = self.RunBazel(args)
    self.assertRegex('\n'.join(stderr), r'processes: .*\bworker\b')
    return args, os.readlink(self.repoDir('my_repo'))

  def deleteEntry(self, contents_dir):
    os.remove(contents_dir + '.recorded_inputs')
    shutil.rmtree(contents_dir)

  def assertWorkerUsesNewRepo(self, args):
    self.ScratchFile('src.txt', ['2'])
    _, _, stderr = self.RunBazel(args)
    self.assertRegex('\n'.join(stderr), r'processes: .*\bworker\b')
    self.AssertFileContentContains(self.Path('bazel-bin/out'), 'contents')

  def testWorkerRestartedAfterItsRepoWasDeleted(self):
    args, old_entry = self.startWorkerThatUsesRepo()

    # As garbage collection does.
    self.deleteEntry(old_entry)

    self.assertWorkerUsesNewRepo(args)

  def testWorkerRestartedAfterItsRepoWasFetchedAgain(self):
    args, old_entry = self.startWorkerThatUsesRepo()

    # The repo now links to a new entry with the same contents, and garbage
    # collection can delete the old one, which no repo links to.
    self.RunBazel(['fetch', '--repo=@my_repo', '--force'])
    self.assertNotEqual(os.readlink(self.repoDir('my_repo')), old_entry)
    self.deleteEntry(old_entry)

    self.assertWorkerUsesNewRepo(args)

  def testGcOfLinkedDuplicateRollsOverToRemainingEntry(self):
    self.setUpRepoUsedByAction()
    self.RunBazel(['build', '//:gen'])
    repo_dir = self.repoDir('my_repo')
    self.RunBazel(['fetch', '--repo=@my_repo', '--force'])
    self.RunBazel(['build', '//:gen'])
    linked_repo = os.readlink(repo_dir)

    # Make the linked entry the older duplicate, which GC removes regardless of
    # its age, as if another server had used the other entry later.
    entry_dir = os.path.dirname(linked_repo)
    (other_inputs,) = [
        os.path.join(entry_dir, name)
        for name in os.listdir(entry_dir)
        if name.endswith('.recorded_inputs')
        and name != os.path.basename(linked_repo) + '.recorded_inputs'
    ]
    os.utime(other_inputs, (4000000000, 4000000000))
    self.RunBazel([
        'build',
        '--repo_contents_cache_gc_max_age=3650d',
        '--repo_contents_cache_gc_idle_delay=1ms',
        '//:gen',
    ])
    for _ in range(10):
      if not os.path.exists(linked_repo):
        break
      time.sleep(0.5)
    self.assertFalse(os.path.exists(linked_repo))

    self.assertBuildSucceedsWithoutReloading([], expect_fetch=False)
    self.assertNotEqual(os.readlink(repo_dir), linked_repo)

  def testExternallyChangedOverrideLinkIsRestored(self):
    if self.IsWindows():
      self.skipTest('Requires creating symlinks')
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
        ['repo = repository_rule(lambda rctx: None)'],
    )
    good = self.ScratchDir('good')
    self.ScratchFile('good/REPO.bazel')
    self.ScratchFile('good/BUILD', ['filegroup(name = "target")'])
    other = self.ScratchDir('other')
    self.ScratchFile('other/REPO.bazel')
    self.ScratchFile('other/BUILD')
    # All commands have to see the override, otherwise they invalidate the repo.
    self.ScratchFile(
        '.bazelrc', ['common --override_repository=+repo+my_repo=%s' % good]
    )
    args = ['build', '--nobuild', '@my_repo//:target']
    self.RunBazel(args)
    repo_dir = self.repoDir('my_repo')

    os.remove(repo_dir)
    os.symlink(other, repo_dir)

    _, _, stderr = self.RunBazel(args)
    self.assertIn('has been modified externally', '\n'.join(stderr))
    self.assertEqual(os.path.realpath(repo_dir), os.path.realpath(good))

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
            '--repo_contents_cache_gc_idle_delay=1s',
            '@my_repo//:haha',
        ],
        cwd=dir_b,
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # GC'd while A's server is alive (after A's earlier cache miss) with
    # subsequent GC run: not cached, but also no crash
    self.sleepUntilCacheEmpty()
    _, _, stderr = self.RunBazel(
        [
            'build',
            '--repo_contents_cache_gc_max_age=1ms',
            '--repo_contents_cache_gc_idle_delay=1s',
            '@my_repo//:haha',
        ],
        cwd=dir_a,
    )
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNoUnexpectedWarning(stderr)

    # GC'd while B's server is alive (after B's earlier cache hit):
    # not cached, but also no crash
    self.sleepUntilCacheEmpty()
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'], cwd=dir_b)
    stderr = '\n'.join(stderr)
    self.assertIn('JUST FETCHED', stderr)
    self.assertNoUnexpectedWarning(stderr)

  def testGc_keepsEntriesLeasedByARunningCommandOfAnotherServer(self):
    self.doTestGc_keepsEntriesLeasedByAnotherServer(earlier_command=False)

  def testGc_keepsEntriesLeasedForAnotherServersCachedRepos(self):
    self.doTestGc_keepsEntriesLeasedByAnotherServer(earlier_command=True)

  def testGc_keepsEntriesLeasedForAnotherServersCachedRepos_defaultCache(self):
    # Use the default repo contents cache under the repository cache instead of
    # setting --repo_contents_cache.
    with open(self._test_bazelrc, 'rt') as f:
      lines = [
          l for l in f if not l.startswith('common --repo_contents_cache=')
      ]
    repository_cache = tempfile.mkdtemp(dir=self._tests_root).replace('\\', '/')
    lines.append('common --repository_cache=%s\n' % repository_cache)
    with open(self._test_bazelrc, 'wt') as f:
      f.writelines(lines)
    self.repo_contents_cache = repository_cache + '/contents'
    self.doTestGc_keepsEntriesLeasedByAnotherServer(earlier_command=True)

  def testGc_keepsEntriesLeasedForAnotherServersCachedRepos_nowDisabled(self):
    self.doTestGc_keepsEntriesLeasedByAnotherServer(
        earlier_command=True,
        later_flags=[
            '--repo_contents_cache=',
            # Otherwise Bazel fetches the linked repos again.
            '--noexperimental_check_external_repository_files',
        ],
    )

  def doTestGc_keepsEntriesLeasedByAnotherServer(
      self, earlier_command, later_flags=()
  ):
    module_bazel_lines = [
        'repo = use_repo_rule("//:repo.bzl", "repo")',
        'repo(name = "my_repo")',
        'repo(name = "other_repo")',
        'blocker = use_repo_rule("//:blocker.bzl", "blocker")',
        'blocker(name = "blocker")',
    ]
    repo_bzl_lines = [
        'def _repo_impl(rctx):',
        '  rctx.file("BUILD", "filegroup(name=\'haha\')")',
        '  print("JUST FETCHED " + rctx.name)',
        '  return rctx.repo_metadata(reproducible=True)',
        'repo = repository_rule(_repo_impl)',
    ]
    blocker_bzl_lines = [
        'def _blocker_impl(rctx):',
        # Using my_repo leases its cache entry for the running command.
        '  used = rctx.path(Label("@my_repo//:BUILD"))',
        '  result = rctx.execute([',
        '      rctx.getenv("WAIT_PYTHON"),',
        '      rctx.path(Label("//:wait.py")),',
        '      rctx.getenv("WAIT_DIR"),',
        '  ], timeout = 120)',
        '  if result.return_code:',
        '    fail(result.stderr)',
        '  rctx.read(used, watch = "no")',
        '  rctx.file("BUILD", "filegroup(name=\'blocker\')")',
        'blocker = repository_rule(_blocker_impl)',
    ]
    wait_py_lines = [
        'import os',
        'import sys',
        'import time',
        'open(os.path.join(sys.argv[1], "started"), "w").close()',
        'for _ in range(1000):',
        '  if os.path.exists(os.path.join(sys.argv[1], "go")):',
        '    sys.exit(0)',
        '  time.sleep(0.1)',
        'sys.exit("timed out waiting for the go file")',
    ]
    # Set up two workspaces, each with its own output base and server, with
    # exactly the same repo definitions (same predeclared inputs).
    dir_a = self.ScratchDir('a')
    dir_b = self.ScratchDir('b')
    for d in ['a', 'b']:
      self.ScratchFile(d + '/MODULE.bazel', module_bazel_lines)
      self.ScratchFile(d + '/BUILD.bazel')
      self.ScratchFile(d + '/repo.bzl', repo_bzl_lines)
      self.ScratchFile(d + '/blocker.bzl', blocker_bzl_lines)
      self.ScratchFile(d + '/wait.py', wait_py_lines)
      self.CopyFile(self.Path('.bazelrc'), d + '/.bazelrc')
    wait_dir = self.ScratchDir('wait')

    # Fetch both repos into the cache in B.
    _, _, stderr = self.RunBazel(
        ['build', '@my_repo//:haha', '@other_repo//:haha'], cwd=dir_b
    )
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    other_entry = os.path.realpath(self.repoDir('other_repo', cwd=dir_b))

    repo_env_flags = [
        '--repo_env=WAIT_PYTHON=' + sys.executable,
        '--repo_env=WAIT_DIR=' + wait_dir,
    ]
    if earlier_command:
      # Set up my_repo from the cache in an earlier command of A, so that the
      # waiting command below gets it from Skyframe without setting it up
      # again. Only the lease of the server keeps its entry then.
      _, _, stderr = self.RunBazel(
          ['build'] + repo_env_flags + ['@my_repo//:haha'], cwd=dir_a
      )
      self.assertNotIn('JUST FETCHED', '\n'.join(stderr))

    # Start a command in A that uses my_repo from the cache and then waits.
    result = {}

    def RunA():
      result['a'] = self.RunBazel(
          ['build', *repo_env_flags, *later_flags, '@blocker//:blocker'],
          cwd=dir_a,
          allow_failure=True,
      )

    thread_a = threading.Thread(target=RunA)
    thread_a.start()
    try:
      while not os.path.exists(os.path.join(wait_dir, 'started')):
        self.assertTrue(thread_a.is_alive(), 'A ended early: %s' % result)
        time.sleep(0.1)

      # Collect everything no running command uses, in B, while A's command
      # runs.
      self.RunBazel(
          [
              'build',
              '--repo_contents_cache_gc_max_age=1ms',
              '--repo_contents_cache_gc_idle_delay=1s',
              '@other_repo//:haha',
          ],
          cwd=dir_b,
      )
      # GC moved other_repo's entry to the trash and, after all entries, has
      # emptied the trash. There is no deadline: if this never happens, the test
      # times out.
      trash = os.path.join(self.repo_contents_cache, 'dx1', '_trash')
      while os.path.exists(other_entry) or os.listdir(trash):
        time.sleep(0.1)
    finally:
      with open(os.path.join(wait_dir, 'go'), 'w'):
        pass
      thread_a.join()

    exit_code, _, stderr = result['a']
    stderr = '\n'.join(stderr)
    self.assertEqual(exit_code, 0, stderr)
    self.assertNotIn('JUST FETCHED', stderr)
    # The entry A's command leased survived B's GC.
    repo_dir_a = self.repoDir('my_repo', cwd=dir_a)
    self.assertRepoCached(repo_dir_a)
    self.assertTrue(os.path.exists(os.path.join(repo_dir_a, 'BUILD')))

  def testGc_keepsEntriesUntilTheProgramOfBazelRunExits(self):
    self.ScratchFile(
        'MODULE.bazel',
        [
            'repo = use_repo_rule("//:repo.bzl", "repo")',
            'repo(name = "my_repo")',
        ],
    )
    self.ScratchFile(
        'repo.bzl',
        [
            'def _repo_impl(rctx):',
            '  rctx.file("BUILD", "exports_files([\'data\'])")',
            '  rctx.file("data")',
            '  return rctx.repo_metadata(reproducible=True)',
            'repo = repository_rule(_repo_impl)',
        ],
    )
    self.ScratchFile(
        'program.bzl',
        [
            'def _program_impl(ctx):',
            '  exe = ctx.actions.declare_file(ctx.label.name + ".bat")',
            '  ctx.actions.write(exe, ctx.attr.content, is_executable = True)',
            '  return DefaultInfo(',
            '      executable = exe,',
            '      runfiles = ctx.runfiles(ctx.files.data),',
            '  )',
            'program = rule(',
            '    _program_impl,',
            '    attrs = {',
            '        "content": attr.string(),',
            '        "data": attr.label_list(allow_files = True),',
            '    },',
            '    executable = True,',
            ')',
        ],
    )
    program_py = self.ScratchFile(
        'program.py',
        [
            'import os',
            'import socket',
            'import subprocess',
            'import sys',
            'port, data, workspace = sys.argv[1:4]',
            'start_server = sys.argv[4:]',
            # The server inherits what the program did, unless its client
            # prevents it.
            'subprocess.run(',
            '    start_server, cwd=workspace, close_fds=False, check=True)',
            'with socket.create_connection(("127.0.0.1", int(port))) as s:',
            '  s.sendall(b"started")',
            '  s.recv(1)',  # Returns once the test closes the connection.
            'sys.exit(0 if os.path.exists(data) else "the data file is gone")',
        ],
    )
    if self.IsWindows():
      content = '@"%s" "%s" %%*' % (sys.executable, program_py)
    else:
      content = '#!/bin/sh\nexec "%s" "%s" "$@"' % (sys.executable, program_py)
    self.ScratchFile(
        'BUILD.bazel',
        [
            'load(":program.bzl", "program")',
            'program(',
            '    name = "program",',
            '    content = %s,' % json.dumps(content),
            '    data = ["@my_repo//:data"],',
            ')',
        ],
    )
    self.RunBazel(['build', '//:program'])
    entry = os.path.realpath(self.repoDir('my_repo'))
    data = os.path.join(entry, 'data')
    self.assertTrue(os.path.exists(data))

    def CollectGarbage(digit):
      # An entry that nobody uses shows how far the garbage collection is.
      entries_dir = os.path.join(self.repo_contents_cache, 'dx1')
      unused = os.path.join(
          entries_dir, digit * 64, '00000000-0000-0000-0000-000000000000'
      )
      os.makedirs(unused)
      with open(unused + '.recorded_inputs', 'w'):
        pass
      self.RunBazel([
          'info',
          '--repo_contents_cache_gc_max_age=1ms',
          '--repo_contents_cache_gc_idle_delay=1s',
          'release',
      ])
      # The trash is emptied after all entries were checked. There is no
      # deadline: if this never happens, the test times out.
      trash = os.path.join(entries_dir, '_trash')
      while os.path.exists(unused) or os.listdir(trash):
        time.sleep(0.1)

    # The program starts another server, which outlives it.
    other_server = ['--output_base=' + self.ScratchDir('other_output_base')]
    start_server = [
        self.Rlocation('io_bazel/src/bazel'),
        '--bazelrc=' + self._test_bazelrc,
        *other_server,
        '--max_idle_secs=0',
        'info',
        'server_pid',
    ]

    result = {}
    with socket.create_server(('127.0.0.1', 0)) as listener:
      port = listener.getsockname()[1]

      def Run():
        try:
          result['run'] = self.RunBazel(
              ['run', '//:program', '--', str(port), data, self._test_cwd]
              + start_server,
              allow_failure=True,
          )
        finally:
          # Wakes up the test if the program never connected.
          try:
            socket.create_connection(('127.0.0.1', port)).close()
          except OSError:
            pass

      thread = threading.Thread(target=Run)
      thread.start()
      connection, _ = listener.accept()
      try:
        self.assertEqual(connection.recv(7), b'started', result)
        CollectGarbage('a')
      finally:
        connection.close()
        thread.join()

    exit_code, _, stderr = result['run']
    self.assertEqual(exit_code, 0, '\n'.join(stderr))

    # Nobody uses the entry any more.
    CollectGarbage('b')
    self.assertFalse(os.path.exists(data))
    # Without its flag, this server would be a new one.
    self.RunBazel([*other_server, '--max_idle_secs=0', 'shutdown'])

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
    self.assertNoUnexpectedWarning(stderr)
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world3\n')

    # Second fetch after deletion: cached
    self.ScratchFile('workspace/in.txt', ['4'])
    _, _, stderr = self.RunBazel(
        ['build', '//:gen'] + extra_args,
        cwd=workspace,
    )
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertNoUnexpectedWarning('\n'.join(stderr))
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
    self.assertNoUnexpectedWarning(stderr)
    with open(os.path.join(workspace, 'bazel-bin/out.txt'), 'r') as f:
      self.assertEqual(f.read(), 'hello world5\n')

  def testReposWithIdenticalContentsShareThem(self):
    if self.IsWindows():
      self.skipTest('the flag has no effect on Windows')
    if os.geteuid() == 0:
      self.skipTest('root can write to read-only files')
    with open(self._test_bazelrc, 'at') as f:
      f.write('common --experimental_repo_contents_cache_read_only\n')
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

    # Fetches the same contents into a second entry.
    self.ScratchFile('repo.bzl', repo_bzl + ['# edited'])
    gc_log = self.runBazelAndWaitForGc(
        ['build', '--repo_contents_cache_gc_idle_delay=1ms', '@my_repo//:haha']
    )

    shared_dir = os.path.realpath(
        os.path.join(self.repo_contents_cache, 'dx1', '_shared')
    )
    contents_dir = os.path.realpath(self.repoDir('my_repo'))
    self.assertEqual(os.path.dirname(contents_dir), shared_dir, gc_log)
    linked = [
        recorded_inputs
        for recorded_inputs in self.recordedInputsFiles()
        if os.path.realpath(os.path.splitext(recorded_inputs)[0])
        == contents_dir
    ]
    self.assertLen(linked, 2)
    with open(os.path.join(contents_dir, 'sub/data')) as f:
      self.assertEqual(f.read(), 'data')

    self.RunBazel(['vendor', '--vendor_dir=vendor', '--repo=@my_repo'])
    with open(
        os.path.join(self._test_cwd, 'vendor/+repo+my_repo/sub/data')
    ) as f:
      self.assertEqual(f.read(), 'data')

  def testCachedRepoIsReadOnly(self):
    if self.IsWindows():
      self.skipTest('the flag has no effect on Windows')
    if os.geteuid() == 0:
      self.skipTest('root can write to read-only files')
    with open(self._test_bazelrc, 'at') as f:
      f.write('common --experimental_repo_contents_cache_read_only\n')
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

    # GC deletes the read-only entry.
    self.RunBazel(['clean', '--expunge'])
    self.runBazelAndWaitForGc([
        'build',
        '--repo_contents_cache_gc_max_age=1ms',
        '--repo_contents_cache_gc_idle_delay=1s',
        '@my_repo//:haha',
    ])
    self.assertFalse(self.hasCacheEntry())
    self.assertFalse(os.path.exists(contents_dir))
    trash_dir = os.path.join(self.repo_contents_cache, 'dx1', '_trash')
    self.assertEmpty(os.listdir(trash_dir))

  def testReadOnlyAndWritableEntriesAreSeparate(self):
    if self.IsWindows():
      self.skipTest('the flag has no effect on Windows')
    if os.geteuid() == 0:
      self.skipTest('root can write to read-only files')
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
    _, _, stderr = self.RunBazel([
        'build',
        '--experimental_repo_contents_cache_read_only',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    repo_dir = self.repoDir('my_repo')
    self.assertRepoCached(repo_dir)
    read_only_contents_dir = os.path.realpath(repo_dir)
    self.assertFalse(os.access(read_only_contents_dir, os.W_OK))

    # Without the flag, the read-only entry isn't used: the repo is fetched
    # again into a writable entry.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    repo_dir = self.repoDir('my_repo')
    self.assertRepoCached(repo_dir)
    writable_contents_dir = os.path.realpath(repo_dir)
    self.assertNotEqual(writable_contents_dir, read_only_contents_dir)
    self.assertTrue(os.access(writable_contents_dir, os.W_OK))
    with open(os.path.join(repo_dir, 'BUILD'), 'a') as f:
      f.write('# edited\n')

    # With the flag, the read-only entry is used again.
    self.RunBazel(['clean', '--expunge'])
    _, _, stderr = self.RunBazel([
        'build',
        '--experimental_repo_contents_cache_read_only',
        '@my_repo//:haha',
    ])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertEqual(
        os.path.realpath(self.repoDir('my_repo')), read_only_contents_dir
    )

  def testReadOnlyFlagChangeAppliesToFetchedRepo(self):
    if self.IsWindows():
      self.skipTest('the flag has no effect on Windows')
    if os.geteuid() == 0:
      self.skipTest('root can write to read-only files')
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
    writable_contents_dir = os.path.realpath(repo_dir)
    self.assertTrue(os.access(writable_contents_dir, os.W_OK))

    # The marker file of the fetched repo is still up-to-date, but the repo is
    # switched to a read-only entry.
    self.RunBazel(['shutdown'])
    _, _, stderr = self.RunBazel([
        'build',
        '--experimental_repo_contents_cache_read_only',
        '@my_repo//:haha',
    ])
    self.assertIn('JUST FETCHED', '\n'.join(stderr))
    self.assertRepoCached(repo_dir)
    read_only_contents_dir = os.path.realpath(repo_dir)
    self.assertNotEqual(read_only_contents_dir, writable_contents_dir)
    self.assertFalse(os.access(read_only_contents_dir, os.W_OK))

    # And back to the writable entry.
    self.RunBazel(['shutdown'])
    _, _, stderr = self.RunBazel(['build', '@my_repo//:haha'])
    self.assertNotIn('JUST FETCHED', '\n'.join(stderr))
    self.assertEqual(os.path.realpath(repo_dir), writable_contents_dir)

  def testVendorCachedRepo_readOnly(self):
    with open(self._test_bazelrc, 'at') as f:
      f.write('common --experimental_repo_contents_cache_read_only\n')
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
    os.rename(
        contents_dir, self.ScratchDir('deleted_entry_again') + '/contents'
    )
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

  def recordedInputsFiles(self):
    files = []
    entries_dir = os.path.join(self.repo_contents_cache, 'dx1')
    if not os.path.isdir(entries_dir):
      return files
    for l1 in os.listdir(entries_dir):
      if l1.startswith('_') and not l1.startswith('_read_only_'):
        continue
      l1_path = os.path.join(entries_dir, l1)
      try:
        l2_names = os.listdir(l1_path)
      except (FileNotFoundError, NotADirectoryError):
        # An entry directory that garbage collection just deleted, or a file.
        continue
      except PermissionError:
        # Windows denies access to a directory while it is being deleted.
        if not self.IsWindows():
          raise
        continue
      for l2 in l2_names:
        if l2.endswith('.recorded_inputs'):
          files.append(os.path.join(l1_path, l2))
    return files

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
    """The recorded inputs files of `scratchToolRepos` by repo name."""
    entries = {}
    for recorded_inputs in self.recordedInputsFiles():
      name_file = os.path.join(
          recorded_inputs[: -len('.recorded_inputs')], 'name.txt'
      )
      if os.path.isfile(name_file):
        with open(name_file) as f:
          entries[f.read()] = recorded_inputs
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
    for recorded_inputs in self.recordedInputsFiles():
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

  def queryOnlyEntries(self):
    # LocalRepoContentsCacheTest checks that the limits delete these first.
    names = []
    for name, recorded_inputs in self.toolEntries().items():
      marker = recorded_inputs[: -len('.recorded_inputs')] + '.query_only'
      if (
          os.path.exists(marker)
          and os.stat(recorded_inputs).st_mtime_ns
          <= os.stat(marker).st_mtime_ns
      ):
        names.append(name)
    return names

  def testQueryMarksTheEntriesThatNoBuildUses(self):
    self.scratchToolRepos()

    # The query fetches the repos of both select() branches.
    self.RunBazel(['query', 'deps(//:tools)'])
    self.assertCountEqual(self.queryOnlyEntries(), ['host_tool', 'other_tool'])

    # The build uses only one of them.
    self.RunBazel(['build', '//:tools'])
    self.assertCountEqual(self.toolEntries(), ['host_tool', 'other_tool'])
    self.assertCountEqual(self.queryOnlyEntries(), ['other_tool'])

  def testBuildWithoutIncrementalStateUsesTheEntriesOfAQuery(self):
    self.scratchToolRepos()
    self.RunBazel(['query', 'deps(//:tools)'])
    self.assertCountEqual(self.queryOnlyEntries(), ['host_tool', 'other_tool'])

    # The graph of this build has no reverse edges to tell what its targets depend
    # on. But it starts empty, so the build sets up the repo it needs again.
    self.RunBazel(['build', '--notrack_incremental_state', '//:tools'])
    self.assertCountEqual(self.queryOnlyEntries(), ['other_tool'])

  def testFetchUsesTheEntriesOfAQuery(self):
    self.scratchToolRepos()
    # `fetch --all` would also fetch the many repos of the real bazel_tools.
    self.ScratchFile('tools_mock/BUILD')
    self.ScratchFile('tools_mock/MODULE.bazel', ['module(name="bazel_tools")'])
    with open(self.Path('MODULE.bazel'), 'a') as f:
      f.write(
          'local_path_override(module_name="bazel_tools", path="tools_mock")\n'
      )
    with open(self.Path('.bazelrc'), 'a') as f:
      f.write('common --override_repository=bazel_tools=tools_mock\n')

    self.RunBazel(['query', '@host_tool//:f + @other_tool//:f'])
    self.assertCountEqual(self.queryOnlyEntries(), ['host_tool', 'other_tool'])

    # The server already has both repos, so these commands don't fetch anything
    # or look anything up in the cache. They still use the repos they ask for.
    self.RunBazel(['fetch', '--repo=@host_tool'])
    self.assertCountEqual(self.queryOnlyEntries(), ['other_tool'])
    self.RunBazel(['fetch', '--all'])
    self.assertCountEqual(self.queryOnlyEntries(), [])


if __name__ == '__main__':
  absltest.main()
