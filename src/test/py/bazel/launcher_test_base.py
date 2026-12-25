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
"""Common code of the tests for the launchers of binaries."""

import os
from src.test.py.bazel import test_base


class LauncherTestBase(test_base.TestBase):

  def setUp(self):
    test_base.TestBase.setUp(self)
    self.UsePrivateRepoContentsCache()

  def _buildAndCheckArgumentPassing(self, package, target_name):
    target = '//%s:%s' % (package, target_name)
    self.RunBazel(['build', target])

    bin1 = self.GetTargetExecutable(target)
    self.assertTrue(os.path.exists(bin1))
    self.assertTrue(os.path.isdir(bin1 + '.runfiles'))

    arguments = ['a', 'a b', '"b"', 'C:\\a\\b\\', '"C:\\a b\\c\\"']
    _, stdout, _ = self.RunProgram([bin1] + arguments)
    self.assertEqual(stdout, arguments)

  def AssertRunfilesManifestContains(self, manifest, entry):
    with open(manifest, 'r') as f:
      for l in f:
        tokens = l.strip().split(' ', 1)
        if len(tokens) == 2 and tokens[0] == entry:
          return
    self.fail('Runfiles manifest "%s" did not contain "%s"' % (manifest, entry))
