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
import subprocess

from absl.testing import absltest
from src.test.py.bazel import test_base


class BazelServerModeTest(test_base.TestBase):

  def testBazelServerMode(self):
    self.ScratchFile('MODULE.bazel')

    _, stdout, _ = self.RunBazel(['info', 'server_pid'])
    pid1 = stdout[0]
    _, stdout, _ = self.RunBazel(['info', 'server_pid'])
    pid2 = stdout[0]
    self.assertEqual(pid1, pid2)

  def testBazelServerModeStressTest(self):
    self.ScratchFile('MODULE.bazel')

    last_pid = None
    for _ in range(10):
      _, stdout, _ = self.RunBazel(
          ['--ignore_all_rc_files', 'info', 'server_pid']
      )
      new_pid = stdout[0]
      if last_pid is not None:
        self.assertEqual(last_pid, new_pid)
      last_pid = new_pid

  def testServerDoesNotInheritFiles(self):
    if self.IsWindows():
      self.skipTest('the client passes no handles to the server on Windows')
    self.ScratchFile('MODULE.bazel')
    self.RunBazel(['shutdown'])

    # As if the client was started by a program that holds a lock on a file it
    # passes on, which would stay locked until the server exits.
    read_fd, write_fd = os.pipe()
    try:
      try:
        subprocess.run(
            [
                self.Rlocation('io_bazel/src/bazel'),
                '--bazelrc=' + self._test_bazelrc,
                'info',
                'server_pid',
            ],
            cwd=self._test_cwd,
            env=self._EnvMap(),
            pass_fds=[write_fd],
            check=True,
        )
      finally:
        os.close(write_fd)
      # Reading raises BlockingIOError if the server, which still runs, has the
      # other end open.
      os.set_blocking(read_fd, False)
      self.assertEqual(os.read(read_fd, 1), b'')
    finally:
      os.close(read_fd)


if __name__ == '__main__':
  absltest.main()
