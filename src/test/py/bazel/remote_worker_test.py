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
"""Tests how TestBase starts the local remote worker."""

import socket
import subprocess
from unittest import mock

from absl.testing import absltest
from src.test.py.bazel import test_base


class RemoteWorkerTest(test_base.TestBase):

  def testPortCannotBeTakenByAnotherProcess(self):
    start_process = subprocess.Popen
    taken_ports = []

    def TakePortAndStartProcess(args, **kwargs):
      # Stands in for a process that binds the worker's port before the worker.
      for arg in args:
        name, _, value = arg.partition('=')
        if name == '--listen_port' and value != '0':
          s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
          self.addCleanup(s.close)
          s.bind(('127.0.0.1', int(value)))
          taken_ports.append(value)
      return start_process(args, **kwargs)

    with mock.patch.object(subprocess, 'Popen', TakePortAndStartProcess):
      port = self.StartRemoteWorker()

    self.assertEmpty(taken_ports)
    # The worker already accepts connections when StartRemoteWorker returns.
    socket.create_connection(('localhost', port)).close()

  def testWorkerThatDoesNotStartFailsTheTest(self):
    with self.assertRaisesRegex(AssertionError, 'Worker exited during startup'):
      self.StartRemoteWorker(['--not_a_worker_option'])
    # tearDown of most tests does this too, before the cleanup that
    # StartRemoteWorker registered stops the worker again.
    self.StopRemoteWorker()


if __name__ == '__main__':
  absltest.main()
